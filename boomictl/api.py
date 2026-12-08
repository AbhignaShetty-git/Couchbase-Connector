"""Thin client for the Boomi AtomSphere Platform API.

Design notes that matter:

* Auth is HTTP Basic. With an API token the username is literally
  "BOOMI_TOKEN.<your-email>" and the password is the token. That prefix is not
  a placeholder -- omit it and you get a 401 that looks like a bad password.

* The Component endpoint speaks XML, not JSON. Everything else
  (PackagedComponent, DeployedPackage, ExecutionRequest, ExecutionRecord)
  speaks JSON. So this client has to handle both content types on the same
  base URL, which is why send() takes an explicit `content_type`.

* Every mutating call routes through send(), and send() honours dry_run by
  printing the exact request it *would* make and returning a canned response.
  That is the whole point: an engineer who does not trust this script can read
  precisely what it intends to do before letting it touch a real account.
"""

from __future__ import annotations

import base64
import json
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from typing import Any

DEFAULT_BASE_URL = "https://api.boomi.com/api/rest/v1"

# The partner path is the ONLY one on which ?overrideAccount= is honoured.
# See Client.override_account for the measurement, and for why using the wrong
# one is worse than an error.
PARTNER_BASE_URL = "https://api.boomi.com/partner/api/rest/v1"


class BoomiError(RuntimeError):
    """An API call failed. Carries status and body for triage."""

    def __init__(self, status: int, url: str, body: str):
        self.status = status
        self.url = url
        self.body = body
        super().__init__(f"{status} from {url}\n{body[:2000]}")


class OverrideAccountError(RuntimeError):
    """An overrideAccount that would have been silently ignored."""


@dataclass
class Client:
    account_id: str
    username: str          # "BOOMI_TOKEN.you@example.com"
    token: str
    base_url: str = DEFAULT_BASE_URL
    dry_run: bool = False
    verbose: bool = False
    timeout: int = 60

    # Operate on a DIFFERENT account than the one that owns the credentials --
    # a parent partner account reaching into one of its children.
    #
    # MEASURED, because the documentation is wrong about this in both
    # directions. Boomi documents overrideAccount as supporting "GET, QUERY,
    # DELETE, EXECUTE, and the action-based operations", which reads as though
    # CREATE is excluded. It is not: a POST /Component through the partner path
    # with this parameter creates the component IN THE CHILD. Verified by
    # creating one and then finding it absent from the parent's
    # ComponentMetadata and present in the child's.
    #
    # The dangerous half is the other direction. On the STANDARD path the
    # parameter is not rejected -- it is IGNORED, and the call returns 200 with
    # the PARENT's data. Asking the standard path for the child's environments
    # returns the parent's three environments and nothing anywhere says so. A
    # deploy built on that answer goes to the wrong account and reports
    # success, which is why __post_init__ refuses the combination outright
    # rather than warning about it.
    override_account: str = ""

    # Requests recorded during a dry run, so tests can assert on them.
    recorded: list[dict[str, Any]] = field(default_factory=list)

    def __post_init__(self) -> None:
        if self.override_account and "/partner/" not in self.base_url:
            raise OverrideAccountError(
                f"override_account={self.override_account!r} with "
                f"base_url={self.base_url!r}.\n"
                f"  The standard path does not reject overrideAccount, it "
                f"IGNORES it: the call returns 200 carrying the "
                f"AUTHENTICATED account's data, so every read looks right and "
                f"every write lands in the wrong account.\n"
                f"  Use {PARTNER_BASE_URL} for cross-account calls.")

    # ---------------------------------------------------------------- helpers

    def url_for(self, path: str) -> str:
        url = f"{self.base_url}/{self.account_id}/{path.lstrip('/')}"
        if self.override_account:
            url += f"?overrideAccount={self.override_account}"
        return url

    def effective_account(self) -> str:
        """The account the API will actually act on."""
        return self.override_account or self.account_id

    def _auth_header(self) -> str:
        raw = f"{self.username}:{self.token}".encode("utf-8")
        return "Basic " + base64.b64encode(raw).decode("ascii")

    # ------------------------------------------------------------------ send

    def send(
        self,
        method: str,
        path: str,
        body: str | None = None,
        content_type: str = "application/json",
        accept: str = "application/json",
    ) -> Any:
        """Perform one API call. Returns parsed JSON, or raw text for XML."""
        url = self.url_for(path)
        headers = {
            "Authorization": self._auth_header(),
            "Accept": accept,
        }
        if body is not None:
            headers["Content-Type"] = content_type

        record = {
            "method": method,
            "url": url,
            "headers": {k: ("<redacted>" if k == "Authorization" else v)
                        for k, v in headers.items()},
            "body": body,
        }
        self.recorded.append(record)

        if self.dry_run:
            # stdout, not stderr: during a dry run the requests ARE the output,
            # and mixing streams makes the ordering unreadable when piped.
            _print_request(record, stream=sys.stdout)
            return _canned_response(method, path, body)

        if self.verbose:
            _print_request(record, stream=sys.stderr)

        data = body.encode("utf-8") if body is not None else None
        req = urllib.request.Request(url, data=data, headers=headers, method=method)

        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                text = resp.read().decode("utf-8")
                status = resp.status
        except urllib.error.HTTPError as e:
            raise BoomiError(e.code, url, e.read().decode("utf-8", "replace")) from None
        except urllib.error.URLError as e:
            raise BoomiError(0, url, f"connection failed: {e.reason}") from None

        if self.verbose:
            print(f"  <- {status} ({len(text)} bytes)", file=sys.stderr)

        if not text.strip():
            return {}
        if accept.startswith("application/xml") or text.lstrip().startswith("<"):
            return text
        return json.loads(text)

    # ------------------------------------------------------------ operations

    def whoami(self) -> dict:
        """Cheapest call that proves credentials and account ID are both right.

        Queries the Account object for this account. A 401 means bad
        credentials; a 403 usually means the token is valid but belongs to a
        different account than --account.
        """
        return self.send("POST", "Account/query", json.dumps({}))

    def get_component(self, component_id: str) -> str:
        """Fetch a component's XML. This is how you seed a template."""
        return self.send(
            "GET", f"Component/{component_id}",
            accept="application/xml",
        )

    def create_component(self, xml: str) -> str:
        return self.send(
            "POST", "Component", body=xml,
            content_type="application/xml", accept="application/xml",
        )

    def update_component(self, component_id: str, xml: str) -> str:
        """Update an existing component.

        The componentId is injected here rather than at the call site so it
        cannot be forgotten -- Boomi returns a 400 ("URL ID ... does not match
        Component ID null") if the body omits it.
        """
        from .components import with_component_id

        return self.send(
            "POST", f"Component/{component_id}",
            body=with_component_id(xml, component_id),
            content_type="application/xml", accept="application/xml",
        )

    def query_components(self, name: str) -> dict:
        """Find a component by exact name, so apply() is idempotent.

        Filters on currentVersion, NOT on deleted. ComponentMetadata holds one
        row per component *version*, and deleting a component adds a new
        current version with deleted=true -- the older rows keep deleted=false
        forever. Filtering on `deleted EQUALS false` therefore happily returns
        a stale v1 row for a component that is actually gone, and the follow-up
        update fails with "Component <id> is deleted".

        So: ask for the current version only, and let find_existing() decide
        what to do with its `deleted` flag.
        """
        q = {
            "QueryFilter": {
                "expression": {
                    "operator": "and",
                    "nestedExpression": [
                        {"argument": [name], "operator": "EQUALS", "property": "name"},
                        {"argument": ["true"], "operator": "EQUALS",
                         "property": "currentVersion"},
                    ],
                }
            }
        }
        return self.send("POST", "ComponentMetadata/query", json.dumps(q))

    def list_connectors(self) -> dict:
        """List the connectors this account is entitled to.

        Needed because a Connection's subType is the connector's opaque
        published ID (e.g. "officialboomi-X3979C-dbv2da-prod"), not a friendly
        name. These vary per connector and per account, so they cannot be
        hardcoded in this tool.
        """
        return self.send("POST", "Connector/query", json.dumps({}))

    def create_packaged_component(self, component_id: str, version: str,
                                  notes: str = "") -> dict:
        payload = {
            "componentId": component_id,
            "packageVersion": version,
            "notes": notes or f"created by boomictl {version}",
        }
        return self.send("POST", "PackagedComponent", json.dumps(payload))

    def find_packaged_component(self, component_id: str,
                                version: str) -> str | None:
        """The packageId for an existing component+version, if there is one.

        Packaging is not idempotent on Boomi's side: a second attempt at the
        same version is a 400, not a no-op. Re-running apply is meant to be
        safe, so look the package up and reuse it rather than failing on the
        step after every component already reconciled cleanly.
        """
        q = {"QueryFilter": {"expression": {
            "operator": "and", "nestedExpression": [
                {"argument": [component_id], "operator": "EQUALS",
                 "property": "componentId"},
                {"argument": [version], "operator": "EQUALS",
                 "property": "packageVersion"},
            ]}}}
        res = self.send("POST", "PackagedComponent/query", json.dumps(q))
        for r in (res.get("result", []) if isinstance(res, dict) else []):
            if r.get("packageId"):
                return r["packageId"]
        return None

    def deploy(self, packaged_component_id: str, environment_id: str,
               notes: str = "") -> dict:
        payload = {
            "environmentId": environment_id,
            "packageId": packaged_component_id,
            "notes": notes or "deployed by boomictl",
        }
        return self.send("POST", "DeployedPackage", json.dumps(payload))

    # ------------------------------------------------------ process schedules
    #
    # A schedule is NOT part of the process component. It belongs to the pairing
    # of a deployed process with a runtime, which is why it has its own object
    # and its own id. A manifest that declares a cron on the start shape and
    # stops there produces a process that never runs on its own -- it only ever
    # executes when something calls ExecutionRequest, and there is no error
    # anywhere to say so.

    def find_process_schedule(self, process_id: str, atom_id: str) -> dict | None:
        """The ProcessSchedules record for one process on one runtime.

        Boomi creates this record on deployment with an EMPTY Schedule list, so
        its existence proves nothing; look at Schedule[] to know whether the
        process will actually run.
        """
        q = {"QueryFilter": {"expression": {
            "operator": "and", "nestedExpression": [
                {"argument": [process_id], "operator": "EQUALS",
                 "property": "processId"},
                {"argument": [atom_id], "operator": "EQUALS",
                 "property": "atomId"},
            ]}}}
        res = self.send("POST", "ProcessSchedules/query", json.dumps(q))
        for r in (res.get("result", []) if isinstance(res, dict) else []):
            return r
        return None

    def set_process_schedule(self, schedule_id: str, process_id: str,
                             atom_id: str, entries: list[dict],
                             max_retry: int = 5) -> dict:
        """Replace the schedule entries. An empty list disables the schedule.

        Update, not create: the record already exists after deployment, and its
        id is derived from the process+runtime pair rather than generated.
        """
        payload = {
            "@type": "ProcessSchedules",
            "id": schedule_id,
            "processId": process_id,
            "atomId": atom_id,
            "Schedule": [dict({"@type": "Schedule"}, **e) for e in entries],
            "Retry": {"@type": "ScheduleRetry", "maxRetry": max_retry,
                      "Schedule": []},
        }
        return self.send("POST", f"ProcessSchedules/{schedule_id}/update",
                         json.dumps(payload))

    def query_environments(self) -> dict:
        return self.send("POST", "Environment/query", json.dumps({}))

    def query_packages(self, component_id: str = "") -> dict:
        """Every package built from a component, newest first is NOT promised.

        PackagedComponent has no "list mine" call, so an empty component_id
        queries the account's packages wholesale. Used read-only, to show what
        a version bump would collide with.
        """
        q: dict = {}
        if component_id:
            q = {"QueryFilter": {"expression": {
                "argument": [component_id], "operator": "EQUALS",
                "property": "componentId"}}}
        return self.send("POST", "PackagedComponent/query", json.dumps(q))

    def query_deployed_packages(self, environment_id: str = "") -> dict:
        """What is currently deployed, optionally scoped to one environment.

        `active` matters: DeployedPackage keeps the history, so an unfiltered
        query returns packages that were superseded years ago alongside the
        one actually running.
        """
        nested = [{"argument": ["true"], "operator": "EQUALS",
                   "property": "active"}]
        if environment_id:
            nested.append({"argument": [environment_id], "operator": "EQUALS",
                           "property": "environmentId"})
        q = {"QueryFilter": {"expression": {
            "operator": "and", "nestedExpression": nested}}}
        return self.send("POST", "DeployedPackage/query", json.dumps(q))

    def execute_process(self, process_id: str, atom_id: str) -> dict:
        payload = {"processId": process_id, "atomId": atom_id}
        return self.send("POST", "ExecutionRequest", json.dumps(payload))

    def query_executions(self, since_iso: str, status: str = "") -> dict:
        nested = [{
            "argument": [since_iso],
            "operator": "GREATER_THAN",
            "property": "executionTime",
        }]
        if status:
            nested.append({
                "argument": [status], "operator": "EQUALS", "property": "status",
            })
        q = {"QueryFilter": {"expression": {
            "operator": "and", "nestedExpression": nested}}}
        return self.send("POST", "ExecutionRecord/query", json.dumps(q))


# ------------------------------------------------------------------ printing

# Secrets appear IN the component XML, so printing a request prints them. Both
# --dry-run and --verbose print requests, which means the obvious way to inspect
# what this tool is about to do was also the way to spray a database password
# across a terminal, a CI log, and a scrollback buffer. Redact at the print
# boundary only: the body that is actually sent is untouched.
_SECRET_PATTERNS = (
    # <AuthSettings user=".." password=".."/>  -- HTTP connector
    re.compile(r'(\bpassword=")[^"]*(")'),
    # <field id="password" type="password" value=".."/>  -- SDK connectors
    re.compile(r'(<field\b[^>]*\btype="password"[^>]*\bvalue=")[^"]*(")'),
    # ...and the same field with the attributes in the other order
    re.compile(r'(<field\b[^>]*\bvalue=")[^"]*("[^>]*\btype="password")'),
)


def _redact_body(body: str | None) -> str | None:
    if not body:
        return body
    for pattern in _SECRET_PATTERNS:
        body = pattern.sub(r'\1<redacted>\2', body)
    return body


def _print_request(record: dict, stream=sys.stderr) -> None:
    print(f"\n  {record['method']} {record['url']}", file=stream)
    for k, v in record["headers"].items():
        print(f"    {k}: {v}", file=stream)
    body = _redact_body(record.get("body"))
    if body:
        preview = body if len(body) <= 4000 else body[:4000] + "\n    ... truncated"
        indented = "\n".join("    " + line for line in preview.splitlines())
        print(indented, file=stream)
    stream.flush()


def _canned_response(method: str, path: str, body: str | None) -> Any:
    """Plausible response shapes so dry-run can walk the whole flow.

    Deliberately marked with a DRYRUN- prefix. If one of these IDs ever shows
    up in a real deployment record, something skipped the dry-run guard.
    """
    p = path.lower()
    if p.startswith("component"):
        return '<bns:Component xmlns:bns="http://api.platform.boomi.com/" '\
               'componentId="DRYRUN-COMPONENT-ID" version="1"/>'
    if p.startswith("packagedcomponent"):
        return {"packageId": "DRYRUN-PACKAGE-ID", "packageVersion": "dry-run",
                "componentId": "DRYRUN-COMPONENT-ID"}
    if p.startswith("deployedpackage"):
        return {"deploymentId": "DRYRUN-DEPLOYMENT-ID",
                "environmentId": "DRYRUN-ENV-ID"}
    if p.startswith("executionrequest"):
        return {"requestId": "DRYRUN-REQUEST-ID"}
    if p.startswith("environment"):
        return {"result": [{"id": "DRYRUN-ENV-ID", "name": "Dev"}]}
    if p.startswith("account"):
        return {"result": [{"accountId": "DRYRUN-ACCOUNT", "name": "dry run"}]}
    return {"result": []}

"""A fake Boomi AtomSphere API, so boomictl can be exercised offline.

This is not a stub that returns 200 to everything. It validates the things a
real Boomi account would reject, which is what makes it useful as a test:

  * HTTP Basic auth present, and the username carries the BOOMI_TOKEN. prefix
  * account ID in the path matches the configured account
  * Component requests are well-formed XML with a type and a name
  * Component POSTs are rejected if they still contain ${PLACEHOLDER} text
  * PackagedComponent / DeployedPackage payloads carry required fields

Every request is recorded so tests can assert on the exact call sequence.

KNOWN LIMITATION: storing a component round-trips the XML through
ElementTree, which does not preserve CDATA sections -- they come back as
escaped text. Real Boomi preserves them. Tests that care about CDATA should
assert on STATE["requests"][*]["body"] (what the tool SENT) rather than on
STATE["components"][*]["xml"] (what this mock stored).
"""

from __future__ import annotations

import base64
import json
import re
import threading
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, HTTPServer

ACCOUNT = "test-account-ABC123"
BNS = "http://api.platform.boomi.com/"

STATE: dict = {
    "schedules": {},
    "requests": [],
    "components": {},     # componentId -> {"name":..., "type":..., "xml":...}
    "packages": {},
    "deployments": {},
    "next_id": 1000,
}


def _new_id(prefix: str) -> str:
    STATE["next_id"] += 1
    return f"{prefix}-{STATE['next_id']}"


_CONNECTION_WRAPPERS = {
    "http": "HttpSettings",
}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):        # keep test output clean
        pass

    # ------------------------------------------------------------ utilities

    def _send(self, code: int, body: str, ctype: str = "application/json"):
        raw = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _err(self, code: int, message: str):
        self._send(code, json.dumps({"error": message}))

    def _check_auth(self) -> bool:
        header = self.headers.get("Authorization", "")
        if not header.startswith("Basic "):
            self._err(401, "missing basic auth")
            return False
        try:
            decoded = base64.b64decode(header[6:]).decode("utf-8")
            user, _, token = decoded.partition(":")
        except Exception:
            self._err(401, "malformed basic auth")
            return False
        if not user.startswith("BOOMI_TOKEN."):
            self._err(401, "username must be BOOMI_TOKEN.<email> when using a token")
            return False
        if not token:
            self._err(401, "empty token")
            return False
        return True

    def _path_parts(self):
        # /api/rest/v1/{account}/{object}[/{id}]
        parts = [p for p in self.path.split("?")[0].split("/") if p]
        try:
            i = parts.index("v1")
        except ValueError:
            return None, None, None
        rest = parts[i + 1:]
        if not rest:
            return None, None, None
        account = rest[0]
        obj = rest[1] if len(rest) > 1 else ""
        ident = rest[2] if len(rest) > 2 else ""
        return account, obj, ident

    def _read_body(self) -> str:
        n = int(self.headers.get("Content-Length", 0) or 0)
        return self.rfile.read(n).decode("utf-8") if n else ""

    # -------------------------------------------------------------- routing

    def do_GET(self):
        self._handle("GET")

    def do_POST(self):
        self._handle("POST")

    def _handle(self, method: str):
        if not self._check_auth():
            return

        account, obj, ident = self._path_parts()
        if account != ACCOUNT:
            self._err(403, f"account {account!r} does not match {ACCOUNT!r}")
            return

        body = self._read_body()
        STATE["requests"].append({
            "method": method, "object": obj, "id": ident,
            "path": self.path, "body": body,
        })

        route = f"{method} {obj}"
        if obj == "Component":
            return self._component(method, ident, body)
        if route == "POST ComponentMetadata/query" or obj == "ComponentMetadata":
            return self._component_query(body)
        if obj == "PackagedComponent":
            return self._packaged(body)
        if obj == "DeployedPackage":
            return self._deployed(body)
        if obj == "Connector":
            return self._send(200, json.dumps({"result": [
                {"name": "Database", "type": "officialboomi-X3979C-dbv2da-prod"},
                {"name": "HTTP Client", "type": "officialboomi-Y1234A-httpv2-prod"}]}))
        if obj == "Environment":
            return self._send(200, json.dumps({"result": [
                {"id": "env-dev-0001", "name": "Dev"},
                {"id": "env-prod-0002", "name": "Prod"}]}))
        if obj == "Account":
            return self._send(200, json.dumps({"result": [
                {"accountId": ACCOUNT, "name": "Test Account", "status": "active"}]}))
        if obj == "ProcessSchedules":
            return self._process_schedules(ident, body)
        if obj == "ExecutionRequest":
            payload = json.loads(body or "{}")
            if not payload.get("processId") or not payload.get("atomId"):
                return self._err(400, "ExecutionRequest needs processId and atomId")
            return self._send(200, json.dumps({"requestId": _new_id("exec-req")}))
        if obj == "ExecutionRecord":
            return self._send(200, json.dumps({"result": [{
                "executionId": "execution-test-1",
                "processName": "CDC-Orders-to-Couchbase",
                "status": "COMPLETE",
                "inboundDocumentCount": 3,
                "errorDocumentCount": 0,
            }]}))

        self._err(404, f"unhandled object {obj!r}")

    def _process_schedules(self, ident: str, body: str):
        """ProcessSchedules query + {id}/update.

        The record EXISTS from deployment with an EMPTY Schedule list, which is
        exactly the trap being modelled: its presence says nothing about whether
        the process will ever run.
        """
        payload = json.loads(body or "{}")
        # The path is ProcessSchedules/query or ProcessSchedules/{id}/update,
        # so the query case arrives with ident == "query".
        if ident in ("", "query"):
            expr = payload.get("QueryFilter", {}).get("expression", {})
            args = {}
            for sub in expr.get("nestedExpression", [expr]):
                if sub.get("property"):
                    args[sub["property"]] = sub["argument"][0]
            key = f"{args.get('atomId','')}:{args.get('processId','')}"
            record = STATE["schedules"].get(key)
            if record is None:
                record = {
                    "@type": "ProcessSchedules",
                    "id": f"sched-{len(STATE['schedules']) + 1}",
                    "processId": args.get("processId", ""),
                    "atomId": args.get("atomId", ""),
                    "Schedule": [],
                    "Retry": {"@type": "ScheduleRetry", "maxRetry": 5,
                              "Schedule": []},
                }
                STATE["schedules"][key] = record
            return self._send(200, json.dumps({"result": [record]}))

        for record in STATE["schedules"].values():
            if record["id"] == ident:
                record["Schedule"] = payload.get("Schedule", [])
                return self._send(200, json.dumps(record))
        return self._err(404, f"no schedule {ident!r}")

    # ----------------------------------------------------------- components

    def _component(self, method: str, ident: str, body: str):
        if method == "GET":
            comp = STATE["components"].get(ident)
            if not comp:
                return self._err(404, f"no component {ident}")
            return self._send(200, comp["xml"], "application/xml")

        # POST: create (no ident) or update (ident)
        # Placeholders inside CDATA are script syntax (Groovy GStrings), not
        # unrendered template variables. Only flag them outside CDATA.
        outside_cdata = re.sub(r"<!\[CDATA\[.*?\]\]>", "", body, flags=re.DOTALL)
        m = re.search(r"\$\{([A-Za-z0-9_]+)\}", outside_cdata)
        if m:
            return self._err(400,
                f"component XML still contains unresolved placeholder "
                f"${{{m.group(1)}}} -- render the template before POSTing")

        try:
            root = ET.fromstring(body)
        except ET.ParseError as e:
            return self._err(400, f"component body is not valid XML: {e}")

        ctype = root.attrib.get("type")
        name = root.attrib.get("name")

        # Confirmed against a live account: Boomi validates a connection
        # against a DIFFERENT schema depending on the connector. The SDK-
        # published connectors (the "officialboomi-..." subTypes) take uniform
        # <field id/type/value> entries in a <GenericConnectionConfig>; the
        # built-ins each have their own vocabulary, so `http` wants
        # <HttpSettings> and rejects the generic shape outright.
        if ctype == "connector-settings":
            subtype = root.attrib.get("subType", "")
            wrapper = _CONNECTION_WRAPPERS.get(subtype, "GenericConnectionConfig")
            cfg = root.find(f".//{wrapper}")
            if cfg is None:
                return self._err(400,
                    f"cvc-elt.1: Cannot find the declaration of element "
                    f"'{wrapper}'. connector-settings with subType "
                    f"'{subtype}' requires a <{wrapper}> element inside "
                    f"<object>")
            if wrapper == "GenericConnectionConfig":
                for f in cfg:
                    if f.tag != "field" or "id" not in f.attrib:
                        return self._err(400,
                            f"cvc-complex-type.2.4.d: Invalid content was found "
                            f"starting with element '{f.tag}'. Expected "
                            f"<field id=... type=... value=.../>")

        # Confirmed live: the operation wrapper is <Operation>, NOT the
        # <GenericConnectorAction> the connection side's naming suggests.
        if ctype == "connector-action":
            if root.find(".//Operation") is None:
                return self._err(400,
                    "The component type object GenericConnectorAction is "
                    "invalid. Provide a valid component type object to "
                    "complete the action.")
        if not ctype:
            return self._err(400, "component is missing the 'type' attribute")
        if not name:
            return self._err(400, "component is missing the 'name' attribute")

        # Real Boomi requires the body's componentId to match the URL on an
        # update. Enforcing it here means the regression is caught offline.
        body_cid = root.attrib.get("componentId")
        if ident and body_cid != ident:
            return self._err(400,
                f"URL ID {ident} does not match Component ID {body_cid}")

        cid = ident or _new_id("comp")
        version = 1
        if ident and ident in STATE["components"]:
            version = STATE["components"][ident]["version"] + 1

        stored = ET.fromstring(body)
        stored.set("componentId", cid)
        stored.set("version", str(version))
        xml = '<?xml version="1.0" encoding="UTF-8"?>\n' + ET.tostring(
            stored, encoding="unicode")

        STATE["components"][cid] = {
            "name": name, "type": ctype, "xml": xml, "version": version,
        }
        return self._send(200, xml, "application/xml")

    def _component_query(self, body: str):
        try:
            q = json.loads(body or "{}")
        except json.JSONDecodeError:
            return self._err(400, "query body is not valid JSON")

        wanted = None
        expr = q.get("QueryFilter", {}).get("expression", {})
        for nested in expr.get("nestedExpression", []):
            if nested.get("property") == "name":
                wanted = (nested.get("argument") or [None])[0]

        results = [
            {"componentId": cid, "name": c["name"], "type": c["type"]}
            for cid, c in STATE["components"].items()
            if wanted is None or c["name"] == wanted
        ]
        return self._send(200, json.dumps({"result": results}))

    # ------------------------------------------------------- package/deploy

    def _packaged(self, body: str):
        payload = json.loads(body or "{}")
        cid = payload.get("componentId")
        if not cid:
            return self._err(400, "PackagedComponent needs componentId")
        if not payload.get("packageVersion"):
            return self._err(400, "PackagedComponent needs packageVersion")
        if cid not in STATE["components"]:
            return self._err(404, f"component {cid} does not exist")

        pid = _new_id("pkg")
        STATE["packages"][pid] = payload
        return self._send(200, json.dumps({
            "packageId": pid,
            "componentId": cid,
            "packageVersion": payload["packageVersion"],
        }))

    def _deployed(self, body: str):
        payload = json.loads(body or "{}")
        pid = payload.get("packageId")
        env = payload.get("environmentId")
        if not pid or not env:
            return self._err(400, "DeployedPackage needs packageId and environmentId")
        if pid not in STATE["packages"]:
            return self._err(404, f"package {pid} does not exist")

        did = _new_id("dep")
        STATE["deployments"][did] = payload
        return self._send(200, json.dumps({
            "deploymentId": did, "packageId": pid, "environmentId": env,
        }))


class MockServer:
    """Context manager that runs the mock on a free port."""

    def __init__(self):
        self.httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_port
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.port}/api/rest/v1"

    def __enter__(self):
        reset()
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.httpd.shutdown()
        self.httpd.server_close()


def reset():
    STATE["requests"].clear()
    STATE["components"].clear()
    STATE["packages"].clear()
    STATE["deployments"].clear()
    STATE["schedules"].clear()
    STATE["next_id"] = 1000


if __name__ == "__main__":
    server = HTTPServer(("127.0.0.1", 8099), Handler)
    print(f"mock Boomi API on http://127.0.0.1:8099/api/rest/v1/{ACCOUNT}")
    print("  export BOOMI_BASE_URL=http://127.0.0.1:8099/api/rest/v1")
    print(f"  export BOOMI_ACCOUNT_ID={ACCOUNT}")
    print("  export BOOMI_USER='BOOMI_TOKEN.you@example.com'")
    print("  export BOOMI_API_TOKEN=anything")
    server.serve_forever()

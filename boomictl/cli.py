"""boomictl -- command line for building Boomi integrations.

    boomictl whoami
    boomictl inspect  <template.xml>
    boomictl export   <componentId> -o templates/process.xml [--as-template]
    boomictl apply    manifests/cdc-orders.json [--dry-run]
    boomictl package  <componentId> --version v1
    boomictl deploy   <packageId> --environment <envId>
    boomictl run      <processId> --atom <atomId>
    boomictl status   --since 1h

Credentials come from the environment, never from flags -- flags land in shell
history and `ps` output:

    export BOOMI_ACCOUNT_ID=your-account-ABC123
    export BOOMI_USER='BOOMI_TOKEN.you@example.com'
    export BOOMI_API_TOKEN='...'
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

from . import components as C
from . import maps as M
from . import process as PR
from . import profiles as PF
from .api import (DEFAULT_BASE_URL, PARTNER_BASE_URL, BoomiError, Client,
                  OverrideAccountError)
from .schema import ComponentType, SCHEDULE_FIELDS, schedule_entry
from .manifest import Manifest, ManifestError


# ----------------------------------------------------------------- plumbing

def build_client(args: argparse.Namespace) -> Client:
    account = os.environ.get("BOOMI_ACCOUNT_ID", "")
    user = os.environ.get("BOOMI_USER", "")
    token = os.environ.get("BOOMI_API_TOKEN", "")

    if getattr(args, "dry_run", False):
        # Dry run must work with no credentials at all, so an engineer can
        # read what the script would do before deciding to trust it.
        account = account or "DRYRUN-ACCOUNT"
        user = user or "BOOMI_TOKEN.dry-run@example.com"
        token = token or "dry-run"
    else:
        missing = [n for n, v in (
            ("BOOMI_ACCOUNT_ID", account),
            ("BOOMI_USER", user),
            ("BOOMI_API_TOKEN", token)) if not v]
        if missing:
            die(f"missing environment variables: {', '.join(missing)}\n"
                f"       (or pass --dry-run to preview without credentials)")

    if user and not user.startswith("BOOMI_TOKEN."):
        warn(f"BOOMI_USER is '{user}' -- when using an API token this must be "
             f"'BOOMI_TOKEN.{user}'. A 401 here looks like a bad password.")

    # Cross-account operation: keep authenticating as BOOMI_ACCOUNT_ID but act
    # on BOOMI_OVERRIDE_ACCOUNT. Setting it implies the partner base URL, and
    # the Client refuses the combination with the standard one -- there the
    # parameter is ignored rather than rejected, so the request would quietly
    # act on the authenticated account instead.
    override = os.environ.get("BOOMI_OVERRIDE_ACCOUNT", "").strip()
    default_base = PARTNER_BASE_URL if override else DEFAULT_BASE_URL

    try:
        return Client(
            account_id=account, username=user, token=token,
            base_url=os.environ.get("BOOMI_BASE_URL", default_base),
            override_account=override,
            dry_run=getattr(args, "dry_run", False),
            verbose=getattr(args, "verbose", False),
        )
    except OverrideAccountError as e:
        die(str(e))
        raise


def die(msg: str) -> None:
    print(f"error: {msg}", file=sys.stderr)
    raise SystemExit(1)


def warn(msg: str) -> None:
    print(f"warning: {msg}", file=sys.stderr)


def ok(msg: str) -> None:
    print(f"  ok  {msg}")


# ----------------------------------------------------------------- commands

def cmd_whoami(args: argparse.Namespace) -> int:
    client = build_client(args)
    res = client.whoami()
    accounts = res.get("result", []) if isinstance(res, dict) else []
    if not accounts:
        warn("authenticated, but the query returned no account records")
        return 0
    for a in accounts:
        print(f"  account: {a.get('accountId')}  name: {a.get('name')}  "
              f"status: {a.get('status', 'n/a')}")
    return 0


def cmd_inspect(args: argparse.Namespace) -> int:
    """Show what variables a template expects, without contacting Boomi."""
    xml = Path(args.template).read_text()
    names = sorted(C.placeholders_in(xml))
    print(f"  template: {args.template}")
    print(f"  size:     {len(xml)} bytes")
    if not names:
        print("  variables: none -- this template is fully static")
        return 0
    print(f"  variables ({len(names)}):")
    for n in names:
        print(f"    ${{{n}}}")
    return 0


def cmd_export(args: argparse.Namespace) -> int:
    """Pull a component's XML down. This is how you seed a template."""
    client = build_client(args)
    xml = client.get_component(args.component_id)

    if args.as_template:
        xml = C.strip_ids(xml)

    if args.output:
        Path(args.output).parent.mkdir(parents=True, exist_ok=True)
        Path(args.output).write_text(xml)
        ok(f"wrote {args.output} ({len(xml)} bytes)")
        if args.as_template:
            print("      account-specific IDs stripped; add ${VAR} placeholders "
                  "where values should vary")
    else:
        print(xml)
    return 0


def cmd_apply(args: argparse.Namespace) -> int:
    """Create or update every component in a manifest, in order."""
    try:
        manifest = Manifest.load(args.manifest)
    except (ManifestError, json.JSONDecodeError) as e:
        die(f"{args.manifest}: {e}")
        return 1

    client = build_client(args)
    resolved: dict[str, str] = {}   # component key -> componentId

    global _MANIFEST_INDEX
    _MANIFEST_INDEX = {c.key: c for c in manifest.components}

    print(f"applying {args.manifest} "
          f"({len(manifest.components)} components)"
          f"{' [DRY RUN]' if client.dry_run else ''}")

    for spec in manifest.components:
        try:
            xml = render_spec(spec, resolved, Path(args.manifest).parent)
        except (C.UnresolvedPlaceholder, FileNotFoundError,
                PR.ProcessGraphError, M.MapError) as e:
            die(f"component '{spec.key}': {e}")
            return 1

        existing = None
        if not client.dry_run and not args.force_create:
            existing = find_existing(client, spec.name)

        if existing:
            if spec.kind == "process" and not client.dry_run:
                server_xml = client.get_component(existing)

                # An existing component is matched BY NAME. If two manifests
                # declare the same process name, applying one silently
                # replaces the other's shape graph -- so refuse when the
                # topology would change, unless the caller says otherwise.
                drift = PR.topology_drift(server_xml, xml)
                if drift and not args.allow_topology_change:
                    die(f"component '{spec.key}': refusing to change the shape "
                        f"graph of the existing process '{spec.name}' "
                        f"({existing}).\n"
                        f"  this manifest {drift}\n"
                        f"  another manifest may declare the same process name. "
                        f"Check which one owns it, then re-run with "
                        f"--allow-topology-change if this really is intended.")
                    return 1

                # Regenerating a process would otherwise drop the extensibility
                # flags the platform stores alongside the shapes.
                xml = PR.preserve_overrides(server_xml, xml)
            response = client.update_component(existing, xml)
            cid = C.component_id_of(response) or existing
            ok(f"{spec.key:<16} updated  {spec.name}  ({cid})")
        else:
            response = client.create_component(xml)
            cid = C.component_id_of(response) or "unknown"
            ok(f"{spec.key:<16} created  {spec.name}  ({cid})")

        resolved[spec.key] = cid
        # Templates commonly reference earlier components by ID.
        resolved[f"{spec.key}_id"] = cid

        # Extensibility is a SECOND pass: it can only be set once the platform
        # has saved the process and populated the processOverrides scaffold.
        if spec.kind == "process" and spec.extensions:
            _apply_extensions(client, spec, cid, resolved)

    if manifest.deploy_component:
        return finish_deploy(client, manifest, resolved, args)

    print(f"\ndone. {len(manifest.components)} components applied.")
    return 0


def _apply_extensions(client: Client, spec, component_id: str,
                      resolved: dict[str, str]) -> None:
    """Mark connection fields extensible, after the process has been saved.

    Boomi only lists a connection's fields under <bns:processOverrides> once
    the process referencing it exists server-side, and it supplies the label
    and xpath for each field. So this re-reads what we just wrote, flips the
    overrideable flags the manifest asked for, and writes it back.

    Without this the fields never appear in Environment Extensions, which in
    turn makes them invisible to anything reading that surface -- including
    the EmbedKit Connections and Mappings screens, which show nothing at all
    and give no hint as to why.
    """
    conns = (spec.extensions or {}).get("connections") or {}
    if not conns:
        return

    wanted: dict[str, list[str]] = {}
    for key, fields in conns.items():
        conn_id = resolved.get(key) or resolved.get(f"{key}_id") or key
        wanted[conn_id] = list(fields)

    if client.dry_run:
        for cid_, fields in wanted.items():
            ok(f"{'':<16} would extend {cid_} -> {fields}")
        return

    current = client.get_component(component_id)
    try:
        patched, report = PR.set_overrideable(current, wanted)
    except PR.ProcessOverrideNotReady as e:
        # Expected on a first create -- warn and carry on, so the rest of the
        # apply (packaging, deployment) still happens.
        warn(f"{spec.key}: extensions not applied -- {e}")
        return
    except PR.ProcessOverrideError as e:
        die(f"component '{spec.key}': {e}")
        raise SystemExit(1)

    if patched == current:
        ok(f"{'':<16} extensions already set")
        return

    client.update_component(component_id, patched)
    for cid_, fields in report.items():
        ok(f"{'':<16} extensible  {cid_}  {fields or '(already set)'}")


def render_spec(spec, resolved: dict[str, str],
                base_dir: Path | None = None) -> str:
    """Turn one manifest entry into component XML.

    Every kind below is GENERATED. The template kind remains only as an escape
    hatch for component types this tool does not model yet.
    """
    if spec.kind == "connection":
        return C.connection(spec.name, spec.connector_type,
                            _expand(spec.fields, resolved, base_dir), spec.folder)

    if spec.kind == "operation":
        return C.operation(
            spec.name, spec.connector_type, spec.action,
            _expand(spec.fields, resolved, base_dir), spec.folder,
            custom_action=spec.custom_action,
            object_type=spec.object_type,
            request_profile=_resolve_ref(spec.request_profile, resolved),
            response_profile=_resolve_ref(spec.response_profile, resolved),
            profile_type=_profile_token(spec.response_profile
                                        or spec.request_profile))

    if spec.kind == "processproperty":
        return C.process_property(
            spec.name, spec.property_name or spec.name,
            spec.data_type, spec.default, spec.persist, spec.folder)

    if spec.kind == "profile.db":
        return PF.database_profile(spec.name, spec.columns, spec.folder)

    if spec.kind == "profile.json":
        return PF.json_profile(spec.name, spec.profile_fields, spec.folder)

    if spec.kind == "map":
        return _render_map(spec, resolved)

    if spec.kind == "process":
        return _render_process(spec, resolved, base_dir)

    if spec.kind == "template":
        xml = Path(spec.template).read_text()
        variables = dict(resolved)
        variables.update(_expand(spec.variables, resolved, base_dir))
        variables.setdefault("NAME", spec.name)
        if spec.folder:
            variables.setdefault("FOLDER", spec.folder)
        return C.render_template(xml, variables)

    raise ValueError(f"unhandled kind {spec.kind}")


def _resolve_ref(key: str | None, resolved: dict[str, str]) -> str | None:
    """A manifest may name another component by key; turn it into its ID."""
    if not key:
        return None
    return resolved.get(f"{key}_id") or resolved.get(key) or key


# A profile's kind decides two different strings, and getting either wrong fails
# silently rather than loudly.
#
#   * `responseProfileType` on an Operation. A connector that returns JSON with
#     an "xml" response profile parses nothing, the connector shape still reports
#     success, and the Map downstream fails with "No data produced from map,
#     please check source profile" -- which points at the Map, three shapes away
#     from the actual mistake. Boomi's Database V2 connector is JSON: it builds
#     each row with a Jackson JsonGenerator (writeStringField/writeNumberField),
#     one flat object per row, keyed by the ResultSet's column labels.
#
#   * the `type` on the Map's profile references.
#
# Both used to be hardcoded here -- xml for operations, db-to-json for maps --
# which worked only for the one pipeline this tool was first written against.
_PROFILE_TOKENS = {
    "profile.db": "database",
    "profile.json": "json",
    "profile.xml": "xml",
    "profile.flatfile": "flatfile",
}

_PROFILE_COMPONENT_TYPES = {
    "profile.db": ComponentType.PROFILE_DB,
    "profile.json": ComponentType.PROFILE_JSON,
    "profile.xml": ComponentType.PROFILE_XML,
    "profile.flatfile": ComponentType.PROFILE_FLATFILE,
}


def _profile_token(profile_key: str | None) -> str:
    """The profile-type token for an Operation's request/responseProfileType."""
    spec = _MANIFEST_INDEX.get(profile_key) if profile_key else None
    if spec is None:
        # An operation may reference a profile that lives outside this manifest.
        # xml is Boomi's own default, so keep it rather than guess.
        return "xml"
    return _PROFILE_TOKENS.get(spec.kind, "xml")


def _profile_component_type(spec) -> str:
    if spec is None:
        return ComponentType.PROFILE_XML
    return _PROFILE_COMPONENT_TYPES.get(spec.kind, ComponentType.PROFILE_XML)


def _profile_keys(spec) -> dict[str, int]:
    """path/column -> the integer key the profile generator assigned it.

    A Map wires elements by this integer and never by name, so this has to agree
    with the profile generator exactly. Both sides come from the same allocator.
    """
    if spec is None:
        return {}
    if spec.kind == "profile.db":
        return PF.db_profile_keys(spec.columns)
    if spec.kind == "profile.json":
        return PF.json_profile_keys(spec.profile_fields)
    return {}


def _render_map(spec, resolved: dict[str, str]) -> str:
    """Build a Map, resolving profile references to component IDs."""
    source_id = resolved.get(f"{spec.source_profile}_id") or spec.source_profile
    dest_id = resolved.get(f"{spec.dest_profile}_id") or spec.dest_profile

    if source_id.startswith("$") or dest_id.startswith("$"):
        raise C.UnresolvedPlaceholder(
            f"map '{spec.key}' references profiles that were not created "
            f"earlier in this manifest: {spec.source_profile}, {spec.dest_profile}")

    mappings, functions = M.from_manifest(
        {"mappings": spec.mappings, "functions": spec.functions}, resolved)

    # Validate destination paths against the destination profile when we can,
    # so a typo fails here rather than silently dropping the field at runtime.
    # The same walk yields the integer keys the Map actually wires to.
    valid_paths = None

    source_spec = _MANIFEST_INDEX.get(spec.source_profile)
    dest_spec = _MANIFEST_INDEX.get(spec.dest_profile)

    source_keys = _profile_keys(source_spec)
    dest_keys = _profile_keys(dest_spec)

    if dest_spec is not None and dest_spec.kind == "profile.json":
        valid_paths = PF.json_paths(dest_spec.profile_fields)

    # Scripting functions carry Groovy, so the map needs the same CDATA
    # finalisation the process does -- otherwise every < and & in the script
    # is escaped into the body.
    return PR.finalize_cdata(M.transformation_map(
        name=spec.name,
        source_profile_id=source_id,
        source_profile_type=_profile_component_type(source_spec),
        dest_profile_id=dest_id,
        dest_profile_type=_profile_component_type(dest_spec),
        mappings=mappings,
        functions=functions,
        folder=spec.folder,
        valid_dest_paths=valid_paths,
        source_keys=source_keys,
        dest_keys=dest_keys,
    ))


def _render_process(spec, resolved: dict[str, str],
                    base_dir: Path | None) -> str:
    """Build a Process from its DAG, resolving component references."""
    nodes = []
    for node in spec.nodes:
        node = json.loads(json.dumps(node))       # deep copy
        config = node.get("config") or {}
        node["config"] = _resolve_config(config, resolved, base_dir)
        nodes.append(node)

    xml = PR.build_process(
        name=spec.name, nodes=nodes, raw_edges=spec.edges, folder=spec.folder,
        stop_if_zero_documents=spec.stop_if_zero_documents)
    return PR.finalize_cdata(xml)


def _resolve_config(config: dict, resolved: dict[str, str],
                    base_dir: Path | None) -> dict:
    """Recursively expand ${...} references inside a shape's config."""
    out = {}
    for k, v in config.items():
        if isinstance(v, str):
            out[k] = _expand({k: v}, resolved, base_dir)[k]
        elif isinstance(v, list):
            out[k] = [
                _resolve_config(i, resolved, base_dir) if isinstance(i, dict)
                else _expand({k: i}, resolved, base_dir)[k] if isinstance(i, str)
                else i
                for i in v
            ]
        elif isinstance(v, dict):
            out[k] = _resolve_config(v, resolved, base_dir)
        else:
            out[k] = v
    return out


# Populated by cmd_apply so _render_map can cross-reference profile specs.
_MANIFEST_INDEX: dict = {}


_ENV_REF = re.compile(r"\$\{env:([A-Za-z_][A-Za-z0-9_]*)\}")


def _expand(values: dict[str, str], resolved: dict[str, str],
            base_dir: Path | None = None) -> dict[str, str]:
    """Let manifest field values reference components, env vars, and files.

    ${pg_conn_id}   -> the componentId created earlier in this run
    ${env:PGPASS}   -> an environment variable, so secrets stay out of the file
    ${file:a/b.groovy} -> the file's contents, inlined

    The file form is what lets the Groovy in integrations/scripts/ stay the single
    source of truth instead of being copy-pasted into a template and drifting.
    """
    out: dict[str, str] = {}
    for k, v in values.items():
        if not isinstance(v, str):
            # Pass numbers and booleans through UNCHANGED. Stringifying here
            # loses the only signal _normalize_fields has for inferring the
            # field's Boomi type, and the connector then reads a String where
            # it expects a Long -- a ClassCastException deep inside the
            # connector at listener startup, not a validation error. It also
            # leaked Python's `True` into XML that wants `true`.
            out[k] = v
            continue

        if "${env:" in v:
            # Substituted ANYWHERE in the value, not only when it is the whole
            # value. "${env:CB_BASE_URL}/query/service" is the obvious thing to
            # write, and matching only the whole-value form let it through
            # untouched -- the literal "${env:...}" then went into a live
            # component and failed as a DNS error at runtime.
            def _env(match: "re.Match") -> str:
                name = match.group(1)
                env_val = os.environ.get(name)
                if env_val is None:
                    raise C.UnresolvedPlaceholder(
                        f"field '{k}' needs environment variable {name}")
                return env_val

            out[k] = _ENV_REF.sub(_env, v)

        elif v.startswith("${file:") and v.endswith("}"):
            rel = v[7:-1]
            path = (base_dir / rel) if base_dir else Path(rel)
            if not path.exists():
                raise FileNotFoundError(
                    f"field '{k}' references missing file: {path}")
            out[k] = path.read_text()

        elif "${" in v:
            out[k] = C.render_template(v, resolved)
        else:
            out[k] = v
    return out


def find_existing(client: Client, name: str) -> str | None:
    """Look up a component by name so apply() is idempotent.

    Without this, re-running apply creates duplicates with identical names,
    which is confusing in the UI and ambiguous for later lookups.
    """
    try:
        res = client.query_components(name)
    except BoomiError as e:
        warn(f"component lookup failed ({e.status}); assuming '{name}' is new")
        return None
    results = res.get("result", []) if isinstance(res, dict) else []
    tombstoned = False
    for r in results:
        if r.get("name") != name:
            continue
        # The query already filters to the current version, but that current
        # version may itself be the delete. A tombstone still owns its name
        # and still answers to GET, so updating one fails confusingly.
        if str(r.get("deleted", "false")).lower() == "true":
            tombstoned = True
            continue
        return r.get("componentId")

    if tombstoned:
        return _find_renamed(client, name)
    return None


def _find_renamed(client: Client, name: str) -> str | None:
    """Find the component Boomi created after refusing to reuse a dead name.

    A deleted component keeps owning its name forever. Create one with the
    same name and Boomi silently stores it as "<name> 2" instead -- so a
    plain re-run creates "<name> 3", then "<name> 4", and apply stops being
    idempotent exactly where a live account can least afford it.

    So: adopt the highest-numbered survivor and say so loudly. Purging the
    tombstone in the UI is the real fix; this keeps re-runs safe until then.
    """
    best_id, best_n = None, 0
    for n in range(2, 12):
        candidate = f"{name} {n}"
        try:
            res = client.query_components(candidate)
        except BoomiError:
            break
        for r in (res.get("result", []) if isinstance(res, dict) else []):
            if (r.get("name") == candidate
                    and str(r.get("deleted", "false")).lower() != "true"):
                best_id, best_n = r.get("componentId"), n

    if best_id:
        warn(f"'{name}' is held by a deleted component, so Boomi renamed "
             f"earlier runs; updating '{name} {best_n}' instead of creating "
             f"another duplicate. Purge the deleted '{name}' in the UI to "
             f"get the name back.")
        return best_id

    warn(f"component '{name}' exists but is deleted; Boomi will store the "
         f"new one as '{name} 2'")
    return None


def finish_deploy(client: Client, manifest: Manifest,
                  resolved: dict[str, str], args) -> int:
    key = manifest.deploy_component
    component_id = resolved.get(key)
    if not component_id:
        die(f"deploy.component '{key}' was not created")
        return 1

    version = manifest.package_version or "v1"
    print(f"\npackaging {key} as {version}")
    try:
        pkg = client.create_packaged_component(component_id, version)
        package_id = pkg.get("packageId", "unknown")
        ok(f"packaged  {package_id}")
    except BoomiError as e:
        if "already exists" not in e.body:
            raise
        package_id = client.find_packaged_component(component_id, version)
        if not package_id:
            die(f"package version '{version}' already exists but could not "
                f"be found to reuse; bump deploy.packageVersion")
            return 1
        ok(f"packaged  {package_id}  (reused existing {version})")

    env_id = resolve_environment(client, manifest.environment)
    if not env_id:
        warn("no environment resolved; skipping deploy")
        return 0

    try:
        dep = client.deploy(package_id, env_id)
        ok(f"deployed  {dep.get('deploymentId', 'unknown')} "
           f"-> environment {env_id}")
    except BoomiError as e:
        if "already deployed" not in e.body.lower():
            raise
        ok(f"deployed  (already current in environment {env_id})")
    _apply_schedule(client, manifest, component_id)
    print("\ndone. Atoms attached to that environment pick it up on the next poll.")
    return 0


def _apply_schedule(client: Client, manifest: Manifest,
                    process_id: str) -> None:
    """Set the deployed process's schedule from its start shape.

    WHY THIS IS PART OF DEPLOY
    --------------------------
    A schedule lives on the process+runtime pairing, not in the process
    component, so `"startType": "schedule"` in a manifest used to be decoration:
    apply printed a warning telling you to go and set it in the UI, and if you
    did not, the process simply never ran. Nothing failed. `ProcessSchedules`
    still returned a record for it -- created at deployment with an EMPTY
    Schedule list -- so even the API looked like it was configured.

    That is how order 40 sat in the replication slot for twenty minutes with a
    fully working pipeline on both sides of it.
    """
    spec = next((c for c in manifest.components if c.kind == "process"), None)
    if spec is None:
        return
    start = next((n for n in spec.nodes
                  if n.get("type") in ("start", "Start")), None)
    config = (start or {}).get("config") or {}
    declared = config.get("schedule") or config.get("cron")
    if not declared:
        return

    atom_id = os.environ.get("BOOMI_ATOM_ID", "")
    if not atom_id:
        warn("start shape declares a schedule but BOOMI_ATOM_ID is not set; "
             "schedule NOT applied -- the process will only run on demand")
        return

    try:
        entry = schedule_entry(declared)
    except ValueError as e:
        die(str(e))
        return

    record = client.find_process_schedule(process_id, atom_id)
    if record is None:
        warn("no ProcessSchedules record for this process+runtime yet; "
             "re-run apply once the Atom has picked up the deployment")
        return

    client.set_process_schedule(record["id"], process_id, atom_id, [entry])
    ok("scheduled " + " ".join(f"{f}={entry[f]}" for f in SCHEDULE_FIELDS))


def resolve_environment(client: Client, wanted: str | None) -> str | None:
    """Accept an environment GUID, its display name, or ${env:VAR}.

    The deploy target is exactly the kind of thing that differs per engineer,
    so hardcoding a name in the manifest guarantees it is wrong for someone.
    ${env:BOOMI_ENVIRONMENT} keeps it in .env with the credentials.
    """
    if not wanted:
        return None
    if wanted.startswith("${env:") and wanted.endswith("}"):
        var = wanted[len("${env:"):-1]
        wanted = os.environ.get(var, "")
        if not wanted:
            # A dry run exists to be runnable with no credentials and no
            # environment -- it prints requests, it never deploys. Failing here
            # would make --dry-run useless precisely when you most want it: on
            # a fresh checkout, before .env is filled in.
            if client.dry_run:
                warn(f"deploy.environment references ${{env:{var}}}, which is "
                     f"not set; dry run continues without a deploy target")
                return None
            die(f"deploy.environment references ${{env:{var}}}, "
                f"which is not set")
            return None
    if len(wanted) >= 32 and "-" in wanted:
        return wanted   # already a GUID
    res = client.query_environments()
    for env in (res.get("result", []) if isinstance(res, dict) else []):
        if env.get("name") == wanted:
            return env.get("id")
    warn(f"no environment named '{wanted}' found")
    return None


def cmd_calibrate(args: argparse.Namespace) -> int:
    """Compare real component XML against what this tool would generate.

    The Boomi component schema is not fully published, so the constants in
    schema.py are a best understanding. This closes the loop: export one real
    component of each kind, run calibrate, and it prints exactly which
    constants disagree with reality.
    """
    import xml.etree.ElementTree as ET
    from . import schema

    real = Path(args.component).read_text()
    try:
        root = ET.fromstring(real)
    except ET.ParseError as e:
        die(f"{args.component}: not valid XML: {e}")
        return 1

    actual_type = root.attrib.get("type", "")
    print(f"  file:           {args.component}")
    print(f"  component type: {actual_type!r}")
    print(f"  name:           {root.attrib.get('name')!r}")

    known = {v: k for k, v in vars(schema.ComponentType).items()
             if isinstance(v, str) and not k.startswith("_")}
    if actual_type in known:
        print(f"  -> matches schema.ComponentType.{known[actual_type]}")
    else:
        print(f"\n  MISMATCH: no ComponentType constant equals {actual_type!r}")
        print(f"  Fix: add or correct a constant in boomictl/schema.py")

    obj = root.find("object")
    if obj is None:
        obj = root.find("{http://api.platform.boomi.com/}object")

    print("\n  --- root attributes ---")
    for k, v in sorted(root.attrib.items()):
        shown = v if len(v) <= 70 else v[:70] + "..."
        print(f"    {k} = {shown!r}")

    if obj is not None:
        print("\n  --- <object> subtree (this is what generators must emit) ---")
        _dump_tree(obj, depth=1, max_depth=args.depth)
    else:
        print("\n  no <object> element found")

    if actual_type == schema.ComponentType.PROCESS:
        shapes = list(root.iter("shape"))
        print(f"\n  shapes: {len(shapes)}")
        seen = sorted({sh.get("shapetype") for sh in shapes})
        known_shapes = {v for k, v in vars(schema.ShapeType).items()
                        if isinstance(v, str) and not k.startswith("_")}
        for st in seen:
            mark = "ok " if st in known_shapes else "NEW"
            print(f"    [{mark}] {st}")
        unknown = [st for st in seen if st not in known_shapes]
        if unknown:
            print(f"\n  Add these to schema.ShapeType: {unknown}")

        attrs = sorted({a for sh in shapes for a in sh.attrib})
        print(f"  shape attributes seen: {attrs}")

    if actual_type == schema.ComponentType.MAP:
        fns = sorted({f.get("type") for f in root.iter("Function") if f.get("type")})
        print(f"\n  map function types: {fns or 'none'}")
        for el in ("FromProfile", "ToProfile", "Mapping", "Function"):
            found = root.find(f".//{el}")
            status = "found" if found is not None else "NOT FOUND"
            extra = f"  attrs={sorted(found.attrib)}" if found is not None else ""
            print(f"    <{el}>: {status}{extra}")

    print("\n  Element names this tool emits are in boomictl/schema.py and the")
    print("  generator modules. Correct them there, then re-run the suite.")
    return 0


def _dump_tree(el, depth: int = 0, max_depth: int = 6,
               seen: dict | None = None) -> None:
    """Print an element tree with attributes, collapsing repeated siblings.

    Repetition is collapsed because a 60-column database profile would
    otherwise bury the structural information under identical <Field> lines.
    """
    if seen is None:
        seen = {}
    if depth > max_depth:
        return

    indent = "    " * depth
    tag = el.tag.split("}")[-1]
    attrs = " ".join(f'{k}="{v}"' for k, v in el.attrib.items())
    text = (el.text or "").strip()
    text_part = f"  text={text[:50]!r}" if text else ""
    print(f"{indent}<{tag}{' ' + attrs if attrs else ''}>{text_part}")

    children = list(el)
    by_tag: dict[str, list] = {}
    for child in children:
        by_tag.setdefault(child.tag, []).append(child)

    for tag_name, group in by_tag.items():
        _dump_tree(group[0], depth + 1, max_depth, seen)
        if len(group) > 1:
            short = tag_name.split("}")[-1]
            print(f"{'    ' * (depth + 1)}... {len(group) - 1} more <{short}>")


def cmd_adopt(args: argparse.Namespace) -> int:
    """Derive manifest fields from a REAL component export.

    This is the antidote to guessing. Rather than inventing field ids for a
    connector, export one that already works and let this transcribe it:

        python3 -m boomictl export <id> -o exports/pg-conn.xml
        python3 -m boomictl adopt exports/pg-conn.xml --key pg_conn

    It prints a manifest block with the exact ids, types and current values.
    Passwords are emitted as ${env:...} placeholders rather than plaintext.
    """
    import xml.etree.ElementTree as ET

    xml = Path(args.component).read_text()
    root = ET.fromstring(xml)

    ctype = root.attrib.get("type", "")
    sub_type = root.attrib.get("subType", "")
    name = root.attrib.get("name", "")

    kind = {
        "connector-settings": "connection",
        "connector-action": "operation",
    }.get(ctype)
    if not kind:
        die(f"adopt supports connection/operation components; got type={ctype!r}")
        return 1

    fields: dict[str, object] = {}
    explicit: list[dict[str, str]] = []
    for f in root.iter("field"):
        fid = f.get("id") or f.get("name")
        if not fid:
            continue
        ftype = f.get("type", "string")
        value = f.get("value", "")

        if ftype == "password" or any(h in fid.lower() for h in
                                      ("password", "secret", "token")):
            value = "${env:" + args.key.upper() + "_" + fid.upper() + "}"
        fields[fid] = value
        explicit.append({"id": fid, "type": ftype, "value": value})

    block = {
        "key": args.key,
        "kind": kind,
        "name": name,
        "connectorType": sub_type,
    }
    action = None
    for el in root.iter():
        if el.get("action"):
            action = el.get("action")
            break
    if kind == "operation" and action:
        block["action"] = action

    block["fields"] = explicit if args.explicit else fields

    print(f"  // adopted from {args.component}")
    print(f"  // {len(explicit)} field(s), connectorType={sub_type!r}")
    print(json.dumps(block, indent=2))

    if args.merge:
        manifest_path = Path(args.merge)
        data = json.loads(manifest_path.read_text())
        replaced = False
        for i, comp in enumerate(data.get("components", [])):
            if comp.get("key") == args.key:
                preserved = {k: v for k, v in comp.items()
                             if k.startswith("_")}
                data["components"][i] = {**block, **preserved}
                replaced = True
        if not replaced:
            die(f"no component with key '{args.key}' in {args.merge}")
            return 1
        manifest_path.write_text(json.dumps(data, indent=2) + "\n")
        print(f"\n  merged into {args.merge}")
    return 0


def cmd_connectors(args: argparse.Namespace) -> int:
    """List connector subType IDs available to this account.

    A Connection's subType is the connector's opaque published ID, not a
    friendly name -- "officialboomi-X3979C-dbv2da-prod" rather than
    "database". Paste the right one into your manifest's connectorType.
    """
    client = build_client(args)
    res = client.list_connectors()
    rows = res.get("result", []) if isinstance(res, dict) else []

    if not rows:
        print("  no connectors returned")
        return 0

    needle = (args.filter or "").lower()
    shown = [r for r in rows
             if not needle
             or needle in str(r.get("name", "")).lower()
             or needle in str(r.get("type", "")).lower()]

    print(f"  {'NAME':<38} TYPE (use as connectorType)")
    for r in sorted(shown, key=lambda x: str(x.get("name", ""))):
        print(f"  {str(r.get('name', ''))[:38]:<38} {r.get('type', '')}")
    print(f"\n  {len(shown)} of {len(rows)} connectors")
    return 0


def cmd_probe(args: argparse.Namespace) -> int:
    """Export every component named in a manifest and dump its real structure.

    The fastest way to calibrate: point it at a manifest whose components
    already exist in the account, and it prints the authoritative XML shape
    for each one.
    """
    from .manifest import Manifest

    client = build_client(args)
    manifest = Manifest.load(args.manifest)

    outdir = Path(args.output_dir)
    outdir.mkdir(parents=True, exist_ok=True)

    for spec in manifest.components:
        cid = find_existing(client, spec.name)
        if not cid:
            print(f"  --  {spec.name}: not present in the account yet")
            continue
        try:
            xml = client.get_component(cid)
        except BoomiError as e:
            print(f"  !!  {spec.name}: export failed ({e.status})")
            continue

        path = outdir / f"{spec.kind}.{spec.key}.xml"
        path.write_text(xml)
        print(f"  ok  {spec.name:<28} {spec.kind:<14} -> {path}")

    print(f"\n  wrote real component XML to {outdir}/")
    print("  Inspect any of them with:  python3 -m boomictl calibrate <file>")
    return 0


def cmd_package(args: argparse.Namespace) -> int:
    client = build_client(args)
    pkg = client.create_packaged_component(args.component_id, args.version, args.notes)
    print(json.dumps(pkg, indent=2))
    return 0


def cmd_deploy(args: argparse.Namespace) -> int:
    client = build_client(args)
    env_id = resolve_environment(client, args.environment)
    if not env_id:
        die(f"could not resolve environment '{args.environment}'")
        return 1
    dep = client.deploy(args.package_id, env_id, args.notes)
    print(json.dumps(dep, indent=2))
    return 0


def cmd_run(args: argparse.Namespace) -> int:
    client = build_client(args)
    res = client.execute_process(args.process_id, args.atom)
    print(json.dumps(res, indent=2))
    print("\nExecution is asynchronous. Poll with:  boomictl status --since 10m")
    return 0


def cmd_status(args: argparse.Namespace) -> int:
    client = build_client(args)
    since = parse_since(args.since)
    res = client.query_executions(since.strftime("%Y-%m-%dT%H:%M:%SZ"), args.status)
    records = res.get("result", []) if isinstance(res, dict) else []

    if not records:
        print(f"  no executions since {since:%Y-%m-%d %H:%M:%S} UTC")
        return 0

    print(f"  {'STATUS':<10} {'PROCESS':<34} {'IN':>6} {'ERR':>5}  EXECUTION ID")
    exit_code = 0
    for r in records:
        status = r.get("status", "?")
        if status.upper() in ("ERROR", "ABORTED"):
            exit_code = 1
        print(f"  {status:<10} {str(r.get('processName', ''))[:34]:<34} "
              f"{r.get('inboundDocumentCount', 0):>6} "
              f"{r.get('errorDocumentCount', 0):>5}  {r.get('executionId', '')}")
    return exit_code


def parse_since(spec: str) -> datetime:
    """Accept 30m / 2h / 3d, or an ISO timestamp."""
    now = datetime.now(timezone.utc)
    units = {"m": "minutes", "h": "hours", "d": "days"}
    if spec and spec[-1] in units and spec[:-1].isdigit():
        return now - timedelta(**{units[spec[-1]]: int(spec[:-1])})
    try:
        return datetime.fromisoformat(spec.replace("Z", "+00:00"))
    except ValueError:
        die(f"cannot parse --since '{spec}' (use 30m, 2h, 3d, or ISO 8601)")
        raise


# --------------------------------------------------------------------- main

def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="boomictl",
        description="Build Boomi integrations from the command line.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__)
    p.add_argument("--verbose", "-v", action="store_true",
                   help="print every HTTP request")
    sub = p.add_subparsers(dest="command", required=True)

    def add_dry_run(sp):
        sp.add_argument("--dry-run", action="store_true",
                        help="print the exact requests without sending them "
                             "(works without credentials)")

    sp = sub.add_parser("whoami", help="verify credentials")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_whoami)

    sp = sub.add_parser("inspect", help="list the variables a template needs")
    sp.add_argument("template")
    sp.set_defaults(func=cmd_inspect, dry_run=False)

    sp = sub.add_parser("export", help="download component XML")
    sp.add_argument("component_id")
    sp.add_argument("-o", "--output")
    sp.add_argument("--as-template", action="store_true",
                    help="strip account-specific IDs for reuse")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_export)

    sp = sub.add_parser("apply", help="create/update components from a manifest")
    sp.add_argument("manifest")
    sp.add_argument("--force-create", action="store_true",
                    help="always create, never look for an existing component")
    sp.add_argument("--allow-topology-change", action="store_true",
                    help="permit replacing an existing process's shape graph "
                         "(refused by default: two manifests declaring the same "
                         "process name would otherwise overwrite each other)")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_apply)

    sp = sub.add_parser("calibrate",
                        help="diff real component XML against this tool's schema")
    sp.add_argument("component", help="path to XML from `boomictl export`")
    sp.add_argument("--depth", type=int, default=6,
                    help="how deep to dump the object subtree")
    sp.set_defaults(func=cmd_calibrate, dry_run=False)

    sp = sub.add_parser("adopt",
                        help="derive manifest fields from a real component export")
    sp.add_argument("component", help="XML from `boomictl export`")
    sp.add_argument("--key", required=True, help="manifest component key")
    sp.add_argument("--explicit", action="store_true",
                    help="emit the explicit id/type/value list form")
    sp.add_argument("--merge", help="write the result into this manifest in place")
    sp.set_defaults(func=cmd_adopt, dry_run=False)

    sp = sub.add_parser("connectors",
                        help="list connector subType IDs for this account")
    sp.add_argument("--filter", default="",
                    help="substring match on name or type, e.g. 'database'")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_connectors)

    sp = sub.add_parser("probe",
                        help="export every component in a manifest that already exists")
    sp.add_argument("manifest")
    sp.add_argument("-o", "--output-dir", default="exports")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_probe)

    sp = sub.add_parser("package", help="create a packaged component")
    sp.add_argument("component_id")
    sp.add_argument("--version", required=True)
    sp.add_argument("--notes", default="")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_package)

    sp = sub.add_parser("deploy", help="deploy a package to an environment")
    sp.add_argument("package_id")
    sp.add_argument("--environment", required=True, help="GUID or name")
    sp.add_argument("--notes", default="")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_deploy)

    sp = sub.add_parser("run", help="trigger a process execution")
    sp.add_argument("process_id")
    sp.add_argument("--atom", required=True)
    add_dry_run(sp)
    sp.set_defaults(func=cmd_run)

    sp = sub.add_parser("status", help="recent execution records")
    sp.add_argument("--since", default="1h")
    sp.add_argument("--status", default="", help="e.g. ERROR")
    add_dry_run(sp)
    sp.set_defaults(func=cmd_status)

    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except BoomiError as e:
        print(f"\nerror: API call failed", file=sys.stderr)
        print(f"  {e.status} {e.url}", file=sys.stderr)
        print(f"  {e.body[:1500]}", file=sys.stderr)
        if e.status == 401:
            print("\n  hint: BOOMI_USER must be 'BOOMI_TOKEN.<email>' when "
                  "using an API token.", file=sys.stderr)
        elif e.status == 400 and ("cvc-complex-type" in e.body
                                  or "not valid" in e.body):
            print("\n  hint: the component XML structure does not match Boomi's "
                  "schema for this component type.", file=sys.stderr)
            print("  Read the real shape from your account, then correct "
                  "boomictl/schema.py and the generator:", file=sys.stderr)
            print("\n    python3 -m boomictl probe manifests/cdc-orders.json -o exports/",
                  file=sys.stderr)
            print("    python3 -m boomictl calibrate exports/<file>.xml\n",
                  file=sys.stderr)
        elif e.status == 400 and "does not match Component ID" in e.body:
            print("\n  hint: an update needs componentId in the request BODY as "
                  "well as the URL. boomictl stamps it automatically -- if you "
                  "see this, a code path bypassed Client.update_component().",
                  file=sys.stderr)
        elif e.status == 403:
            print("\n  hint: credentials are valid but likely belong to a "
                  "different account than BOOMI_ACCOUNT_ID.", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())

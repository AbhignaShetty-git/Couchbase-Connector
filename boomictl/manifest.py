"""Declarative manifest: the thing you edit instead of clicking.

The manifest is JSON (stdlib only -- no PyYAML dependency). It describes every
component the integration needs, in dependency order, and `boomictl apply`
reconciles it against the account.

Ordering is explicit rather than inferred. A topological sort would be more
elegant, but component dependencies in Boomi are expressed inside opaque XML
we deliberately do not parse (see components.py). Explicit order is honest
about that and trivially reviewable in a diff.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field as dc_field
from pathlib import Path
from typing import Any


class ManifestError(ValueError):
    pass


@dataclass
class ComponentSpec:
    key: str                      # local handle, e.g. "pg_conn"
    kind: str                     # connection | operation | processproperty | template
    name: str                     # the name shown in Boomi
    folder: str | None = None
    connector_type: str | None = None
    action: str | None = None
    custom_action: str | None = None
    object_type: str | None = None
    request_profile: str | None = None
    response_profile: str | None = None
    fields: dict[str, str] = dc_field(default_factory=dict)
    template: str | None = None   # path, for kind=template
    variables: dict[str, str] = dc_field(default_factory=dict)

    # process-property specifics
    property_name: str | None = None
    data_type: str = "string"
    default: str = ""
    persist: bool = True

    # profile specifics
    columns: list = dc_field(default_factory=list)          # kind=profile.db
    profile_fields: dict = dc_field(default_factory=dict)   # kind=profile.json

    # map specifics
    source_profile: str | None = None
    dest_profile: str | None = None
    mappings: list = dc_field(default_factory=list)
    functions: list = dc_field(default_factory=list)

    # process specifics
    nodes: list = dc_field(default_factory=list)
    edges: list = dc_field(default_factory=list)

    # Which connection fields the process exposes as environment extensions.
    #   {"connections": {"<component key>": ["url", "username"]}}
    # Applied in a second pass after the process is saved -- see
    # process.set_overrideable() for why it cannot be emitted up front.
    extensions: dict = dc_field(default_factory=dict)

    # "end quietly when the source returned nothing" -- a process attribute,
    # NOT a decision shape. See process.build_process().
    stop_if_zero_documents: bool = False


@dataclass
class Manifest:
    folder: str | None
    components: list[ComponentSpec]
    package_version: str | None = None
    environment: str | None = None
    deploy_component: str | None = None   # component key to package + deploy

    @staticmethod
    def load(path: str | Path) -> "Manifest":
        raw = json.loads(Path(path).read_text())
        return Manifest.from_dict(raw, base_dir=Path(path).parent)

    @staticmethod
    def from_dict(raw: dict[str, Any], base_dir: Path | None = None) -> "Manifest":
        if "components" not in raw:
            raise ManifestError("manifest is missing a 'components' list")

        folder = raw.get("folder")
        specs: list[ComponentSpec] = []
        seen: set[str] = set()

        for i, item in enumerate(raw["components"]):
            for required in ("key", "kind", "name"):
                if required not in item:
                    raise ManifestError(
                        f"component #{i} is missing required field '{required}'")

            key = item["key"]
            if key in seen:
                raise ManifestError(f"duplicate component key '{key}'")
            seen.add(key)

            kind = item["kind"]
            if kind not in ("connection", "operation", "processproperty", "template",
                             "profile.db", "profile.json", "map", "process"):
                raise ManifestError(f"component '{key}' has unknown kind '{kind}'")

            template = item.get("template")
            if kind == "template":
                if not template:
                    raise ManifestError(
                        f"component '{key}' is kind=template but has no 'template' path")
                if base_dir is not None:
                    template = str((base_dir / template).resolve())
            if kind == "operation" and not item.get("action"):
                raise ManifestError(f"operation '{key}' needs an 'action'")
            if kind in ("connection", "operation") and not item.get("connectorType"):
                raise ManifestError(f"component '{key}' needs a 'connectorType'")

            if kind == "map":
                for req in ("sourceProfile", "destProfile"):
                    if not item.get(req):
                        raise ManifestError(f"map '{key}' needs '{req}'")
            if kind == "process":
                ext = item.get("extensions") or {}
                if ext and not isinstance(ext.get("connections", {}), dict):
                    raise ManifestError(
                        f"process '{key}': extensions.connections must be an "
                        f"object mapping component keys to field-id lists")
                if not item.get("nodes"):
                    raise ManifestError(f"process '{key}' needs 'nodes'")
                if not item.get("edges"):
                    raise ManifestError(f"process '{key}' needs 'edges'")

            specs.append(ComponentSpec(
                key=key,
                kind=kind,
                name=item["name"],
                folder=item.get("folder", folder),
                connector_type=item.get("connectorType"),
                action=item.get("action"),
                custom_action=item.get("customAction"),
                object_type=item.get("objectType"),
                request_profile=item.get("requestProfile"),
                response_profile=item.get("responseProfile"),
                fields=item.get("fields", {}),
                template=template,
                variables=item.get("variables", {}),
                property_name=item.get("propertyName"),
                data_type=item.get("dataType", "string"),
                default=item.get("default", ""),
                persist=item.get("persist", True),
                columns=item.get("columns", []),
                profile_fields=item.get("profileFields", {}),
                source_profile=item.get("sourceProfile"),
                dest_profile=item.get("destProfile"),
                mappings=item.get("mappings", []),
                functions=item.get("functions", []),
                nodes=item.get("nodes", []),
                edges=item.get("edges", []),
                extensions=item.get("extensions", {}),
                stop_if_zero_documents=item.get("stopProcessingIfZeroDocuments", False),
            ))

        deploy = raw.get("deploy", {})
        deploy_key = deploy.get("component")
        if deploy_key and deploy_key not in seen:
            raise ManifestError(
                f"deploy.component '{deploy_key}' is not a component key in this manifest")

        return Manifest(
            folder=folder,
            components=specs,
            package_version=deploy.get("packageVersion"),
            environment=deploy.get("environment"),
            deploy_component=deploy_key,
        )

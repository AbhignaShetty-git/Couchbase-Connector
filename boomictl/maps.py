"""Generate Map components.

A Map is a bipartite graph: source profile fields on the left, destination
fields on the right, with optional FUNCTIONS in between. Three mapping shapes
exist and the generator supports all three:

    direct      source field  ->  destination field
    function    source fields ->  function  ->  destination field
    default     constant      ->  destination field

The CDC map needs all of them:

    id                    --concat("order::", id)-->  key
    customer_id           -------------------------->  value/customer_id
    (constant)            -------------------------->  value/_meta/src
    is_deleted            --if(true,"d","u")-------->  value/_meta/op
    updated_at            --dateToEpoch------------->  value/_meta/lsn
    (current date)        -------------------------->  value/_meta/ingestedAt
"""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field as dc_field
from typing import Any

from .schema import BNS, ComponentType, MapFunction, map_function_category

ET.register_namespace("bns", BNS)


class MapError(ValueError):
    pass


@dataclass
class FunctionStep:
    """One function node between source and destination.

    key       local handle, referenced by mappings via from_function
    type      a MapFunction constant
    inputs    [{"from": "<source path>"} | {"value": "<constant>"}]
    config    function-specific settings (e.g. the delimiter for a concat)
    """
    key: str
    type: str
    inputs: list[dict[str, str]] = dc_field(default_factory=list)
    config: dict[str, str] = dc_field(default_factory=dict)


@dataclass
class Mapping:
    """One wire into a destination field. Exactly one source must be set."""
    to: str
    from_path: str | None = None
    from_function: str | None = None
    default: str | None = None

    def validate(self) -> None:
        sources = [s for s in (self.from_path, self.from_function, self.default)
                   if s is not None]
        if len(sources) != 1:
            raise MapError(
                f"mapping to '{self.to}' must have exactly one source "
                f"(from/fromFunction/default), got {len(sources)}")


def transformation_map(name: str,
                       source_profile_id: str,
                       source_profile_type: str,
                       dest_profile_id: str,
                       dest_profile_type: str,
                       mappings: list[Mapping],
                       functions: list[FunctionStep] | None = None,
                       folder: str | None = None,
                       valid_dest_paths: list[str] | None = None,
                       source_keys: dict[str, int] | None = None,
                       dest_keys: dict[str, int] | None = None) -> str:
    """Build the Map component XML.

    Boomi wires elements by INTEGER KEY, not by path. `Mapping` carries
    fromKey/toKey plus fromType/toType drawn from {profile, function,
    floater}, so a single element type expresses all three shapes:

        profile  -> profile     a direct wire
        profile  -> function    a source field feeding a function input
        function -> profile     a function output landing on a destination

    A constant is not a Mapping at all -- it is a <Default toKey= value=/>
    under <Defaults>. Getting that wrong produces "Attribute 'default' is not
    allowed to appear in element 'Mapping'".

    source_keys/dest_keys come from profiles.db_profile_keys() and
    profiles.json_profile_keys(); without them the paths in the manifest
    cannot be resolved to keys and this raises rather than emitting a map
    that saves and silently wires nothing.
    """
    functions = functions or []
    known_functions = {f.key for f in functions}

    seen_targets: set[str] = set()
    for m in mappings:
        m.validate()

        if m.to in seen_targets:
            # Two wires into one field is not an error in Boomi -- last write
            # wins -- but it is almost always a mistake, and a silent one.
            raise MapError(f"destination '{m.to}' is mapped more than once")
        seen_targets.add(m.to)

        if m.from_function and m.from_function not in known_functions:
            raise MapError(
                f"mapping to '{m.to}' references unknown function "
                f"'{m.from_function}'; defined: {sorted(known_functions)}")

        if valid_dest_paths is not None and m.to not in valid_dest_paths:
            raise MapError(
                f"destination path '{m.to}' is not in the destination "
                f"profile. Valid paths: {sorted(valid_dest_paths)}")

    for fn in functions:
        if not fn.inputs:
            raise MapError(f"function '{fn.key}' has no inputs")
        try:
            map_function_category(fn.type)
        except ValueError as e:
            raise MapError(str(e)) from None

    source_keys = source_keys or {}
    dest_keys = dest_keys or {}

    def src_key(path: str) -> int:
        if path not in source_keys:
            raise MapError(
                f"source path '{path}' is not in the source profile. "
                f"Valid: {sorted(source_keys)}")
        return source_keys[path]

    def dst_key(path: str) -> int:
        if path not in dest_keys:
            raise MapError(
                f"destination path '{path}' is not in the destination "
                f"profile. Valid: {sorted(dest_keys)}")
        return dest_keys[path]

    # Function steps get their own integer keys, and so do their inputs and
    # outputs -- those are what the profile<->function wires point at.
    fn_keys = {fn.key: i for i, fn in enumerate(functions, start=1)}

    attrs = {"type": ComponentType.MAP, "name": name}
    if folder:
        attrs["folderFullPath"] = folder
    root = ET.Element(f"{{{BNS}}}Component", attrs)

    obj = ET.SubElement(root, f"{{{BNS}}}object")
    map_el = ET.SubElement(obj, "Map", {
        "fromProfile": source_profile_id,
        "toProfile": dest_profile_id,
    })

    # ---- Mappings ------------------------------------------------------
    #
    # ORDER IS LOAD-BEARING, and this is the single nastiest thing in this
    # module. Boomi reads the source document ONCE, in element order, and fires
    # each mapping as it passes that source element. A mapping whose fromKey the
    # walk has already gone past is never fired -- and never reported. The
    # component saves, the map runs, the shape says "executed successfully", and
    # the field is simply absent from the output.
    #
    # Observed exactly: a map wiring source keys 7,8,9,10 and then 6,3,4,5
    # produced a document containing the first four fields and none of the last
    # four. Nothing in the process log mentioned it; the loss was only visible by
    # dumping the mapped document from a script.
    #
    # So every profile-sourced wire is emitted in ascending fromKey order,
    # regardless of the order the manifest lists them in. Function outputs come
    # last: by then the whole source document has been read, so every function
    # input has its value.
    maps_el = ET.SubElement(map_el, "Mappings")

    # (sort_key, attrs) -- a stable sort keeps the manifest's order among wires
    # that share a source element, which is where the author's intent shows.
    pending: list[tuple[int, dict[str, str]]] = []

    # source field -> function input
    for fn in functions:
        for position, inp in enumerate(fn.inputs, start=1):
            if "from" not in inp:
                continue          # a literal input is carried on <Input default=>
            key = src_key(inp["from"])
            pending.append((key, {
                "fromType": "profile",
                "fromKey": str(key),
                "toType": "function",
                "toFunction": str(fn_keys[fn.key]),
                "toKey": str(position),
            }))

    from_functions: list[dict[str, str]] = []
    for m in mappings:
        if m.default is not None:
            continue              # emitted under <Defaults> below
        if m.from_function is not None:
            from_functions.append({
                "fromType": "function",
                "fromFunction": str(fn_keys[m.from_function]),
                "fromKey": "1",
                "toType": "profile",
                "toKey": str(dst_key(m.to)),
            })
        else:
            key = src_key(m.from_path or "")
            pending.append((key, {
                "fromType": "profile",
                "fromKey": str(key),
                "toType": "profile",
                "toKey": str(dst_key(m.to)),
            }))

    pending.sort(key=lambda item: item[0])
    for _, mapping_attrs in pending:
        ET.SubElement(maps_el, "Mapping", mapping_attrs)
    for mapping_attrs in from_functions:
        ET.SubElement(maps_el, "Mapping", mapping_attrs)

    # ---- Functions -----------------------------------------------------
    if functions:
        fns_el = ET.SubElement(map_el, "Functions")
        for fn in functions:
            fn_el = ET.SubElement(fns_el, "FunctionStep", {
                "key": str(fn_keys[fn.key]),
                "name": fn.key,
                "type": fn.type,
                "category": map_function_category(fn.type),
                "position": str(fn_keys[fn.key]),
            })
            inputs_el = ET.SubElement(fn_el, "Inputs")
            for position, inp in enumerate(fn.inputs, start=1):
                input_attrs = {"key": str(position), "name": f"input{position}"}
                if "value" in inp:
                    input_attrs["default"] = inp["value"]
                elif "from" not in inp:
                    raise MapError(
                        f"function '{fn.key}' input #{position} needs "
                        f"'from' or 'value'")
                ET.SubElement(inputs_el, "Input", input_attrs)

            outputs_el = ET.SubElement(fn_el, "Outputs")
            ET.SubElement(outputs_el, "Output", {"key": "1", "name": "result"})

            cfg_el = ET.SubElement(fn_el, "Configuration")
            _emit_function_config(cfg_el, fn)

    # ---- Defaults ------------------------------------------------------
    constants = [m for m in mappings if m.default is not None]
    if constants:
        defaults_el = ET.SubElement(map_el, "Defaults")
        for m in constants:
            ET.SubElement(defaults_el, "Default", {
                "toKey": str(dst_key(m.to)),
                "value": m.default or "",
            })

    return ('<?xml version="1.0" encoding="UTF-8"?>\n'
            + ET.tostring(root, encoding="unicode"))


def _emit_function_config(parent: ET.Element, fn: "FunctionStep") -> None:
    """The <Configuration> child, which only SOME function types have.

    The element name is the function type, and the set is fixed -- inventing a
    child for a type that has none is a 400. Types outside the set take an
    empty <Configuration/>.
    """
    if fn.type == MapFunction.SCRIPTING:
        script = ET.SubElement(parent, "Scripting", {
            "language": fn.config.get("language", "groovy")})
        ET.SubElement(script, "ScriptToExecute").text = (
            "@@CDATA_START@@" + fn.config.get("script", "") + "@@CDATA_END@@")
        for i, _ in enumerate(fn.inputs, start=1):
            ET.SubElement(script, "Input", {
                "index": str(i), "name": f"input{i}", "dataType": "character"})
        ET.SubElement(script, "Output", {
            "index": "1", "name": "result", "dataType": "character"})
        return

    if fn.type not in _CONFIGURABLE_FUNCTIONS:
        # Most function types have NO <Configuration> child in Boomi's
        # function.xsd -- CurrentDate and DateFormat among them. A manifest that
        # sets `format` on a CurrentDate is asking for something the component
        # cannot express, and the result is Boomi's default rendering
        # ("20260827 074452.270" rather than an ISO timestamp). Say so instead of
        # dropping it: use a Scripting function when you need exact control.
        if fn.config:
            print(f"  warning: map function '{fn.key}' is type {fn.type}, which "
                  f"has no <Configuration> in Boomi's schema; "
                  f"{sorted(fn.config)} ignored. Use a Scripting function for "
                  f"exact control.", file=sys.stderr)
        return

    accepted = _CONFIG_ATTRIBUTES.get(fn.type, ())
    dropped = sorted(k for k in fn.config if k not in accepted)
    if dropped and fn.type != "Scripting":
        print(f"  warning: map function '{fn.key}' ({fn.type}) does not accept "
              f"{dropped}; ignored.", file=sys.stderr)

    attrs = {k: str(v) for k, v in fn.config.items() if k in accepted}
    ET.SubElement(parent, fn.type, attrs)


# Function types whose <Configuration> carries a child element named after
# them. Everything else takes an empty <Configuration/>.
_CONFIGURABLE_FUNCTIONS = {
    "CrossRefLookup", "ConnectorCall", "DefinedProcessProperty",
    "DocumentCacheLookup", "DocumentProperty", "Scripting", "SequentialValue",
    "SimpleLookup", "SqlLookup", "StringConcat", "StringSplit",
    "TradingPartnerSet", "JapaneseCharacterConversion",
}

# The attributes each config element actually accepts. Anything else in a
# manifest's `config` is dropped rather than sent and 400'd.
_CONFIG_ATTRIBUTES = {
    "StringConcat": ("delimiter", "fixedLength"),
    "StringSplit": ("delimiter",),
    "SequentialValue": ("key",),
}


def from_manifest(spec: dict[str, Any], resolved: dict[str, str],
                  valid_dest_paths: list[str] | None = None) -> tuple[
                      list[Mapping], list[FunctionStep]]:
    """Parse the manifest's map definition into typed objects."""
    functions = [
        FunctionStep(
            key=f["key"],
            type=f["type"],
            inputs=f.get("inputs", []),
            config=f.get("config", {}),
        )
        for f in spec.get("functions", [])
    ]
    mappings = [
        Mapping(
            to=m["to"],
            from_path=m.get("from"),
            from_function=m.get("fromFunction"),
            default=m.get("default"),
        )
        for m in spec.get("mappings", [])
    ]
    return mappings, functions

"""Generate Process components from a declared DAG.

A Boomi process IS a directed acyclic graph of shapes. The UI makes you place
that graph by hand; this module takes nodes and edges and derives the rest.

    nodes  = [{"id": "start", "type": "start", ...}, ...]
    edges  = [["start", "read_wm"], ["read_wm", "pg_query"], ...]

What the generator adds on top of a plain edge list:

  * TOPOLOGICAL VALIDATION -- a cycle in a Boomi process is not a loop, it is
    a process that will not execute. Catching it here beats catching it in
    Process Reporting.
  * REACHABILITY -- an orphaned shape silently never runs. Flagged as an error.
  * TERMINATION -- every path must end in a stop/return shape, or documents
    vanish with no diagnostic.
  * AUTO-LAYOUT -- longest-path levelling assigns x/y so the generated canvas
    is readable when someone inevitably opens it in the UI to debug.

Labelled edges express branching. A decision shape needs exactly two outgoing
edges labelled true and false; a try/catch needs try and catch.
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict, deque
from typing import Any

from .schema import (BNS, CONFIG_ELEMENT_OVERRIDES, ComponentType, Layout,
                     ShapeType, shape_type)

ET.register_namespace("bns", BNS)


class ProcessGraphError(ValueError):
    pass


TERMINAL_SHAPES = {ShapeType.STOP, ShapeType.RETURN_DOCUMENTS, ShapeType.EXCEPTION}

# Shapes that must fan out on labelled edges, and the labels they require.
BRANCHING_SHAPES = {
    ShapeType.DECISION: {"true", "false"},
    ShapeType.TRY_CATCH: {"try", "catch"},
}


class Edge:
    __slots__ = ("source", "target", "label")

    def __init__(self, source: str, target: str, label: str | None = None):
        self.source = source
        self.target = target
        self.label = label

    @staticmethod
    def parse(raw: Any) -> "Edge":
        if isinstance(raw, dict):
            return Edge(raw["from"], raw["to"], raw.get("label"))
        if isinstance(raw, (list, tuple)):
            if len(raw) == 2:
                return Edge(raw[0], raw[1])
            if len(raw) == 3:
                return Edge(raw[0], raw[1], raw[2])
        raise ProcessGraphError(
            f"edge must be [from, to], [from, to, label], or "
            f"{{from,to,label}}; got {raw!r}")

    def __repr__(self) -> str:
        arrow = f"-{self.label}->" if self.label else "->"
        return f"{self.source} {arrow} {self.target}"


def validate_graph(nodes: list[dict], edges: list[Edge]) -> list[str]:
    """Return topologically ordered node ids, or raise with a precise reason."""
    ids = [n["id"] for n in nodes]
    if len(ids) != len(set(ids)):
        dupes = sorted({i for i in ids if ids.count(i) > 1})
        raise ProcessGraphError(f"duplicate node ids: {dupes}")

    by_id = {n["id"]: n for n in nodes}

    for e in edges:
        if e.source not in by_id:
            raise ProcessGraphError(f"edge {e} references unknown node '{e.source}'")
        if e.target not in by_id:
            raise ProcessGraphError(f"edge {e} references unknown node '{e.target}'")

    outgoing: dict[str, list[Edge]] = defaultdict(list)
    indegree: dict[str, int] = {i: 0 for i in ids}
    for e in edges:
        outgoing[e.source].append(e)
        indegree[e.target] += 1

    starts = [n for n in nodes if n["type"] == ShapeType.START]
    if len(starts) != 1:
        raise ProcessGraphError(
            f"a process needs exactly one start shape, found {len(starts)}")
    start_id = starts[0]["id"]

    # Branching shapes must carry the right labels, or the process silently
    # takes one path and drops the other.
    for node in nodes:
        required = BRANCHING_SHAPES.get(node["type"])
        if not required:
            continue
        labels = {e.label for e in outgoing[node["id"]] if e.label}
        if labels != required:
            raise ProcessGraphError(
                f"{node['type']} shape '{node['id']}' needs outgoing edges "
                f"labelled {sorted(required)}, found {sorted(labels) or 'none'}")

    # Kahn's algorithm: topological order, and a cycle detector for free.
    queue = deque([i for i in ids if indegree[i] == 0])
    order: list[str] = []
    remaining = dict(indegree)
    while queue:
        current = queue.popleft()
        order.append(current)
        for e in outgoing[current]:
            remaining[e.target] -= 1
            if remaining[e.target] == 0:
                queue.append(e.target)

    if len(order) != len(ids):
        stuck = sorted(set(ids) - set(order))
        raise ProcessGraphError(
            f"process graph contains a cycle involving: {stuck}. "
            f"A Boomi process is a DAG; loops belong inside a Flow Control "
            f"shape or a subprocess, not in the shape graph.")

    # Reachability from start.
    seen = {start_id}
    stack = [start_id]
    while stack:
        current = stack.pop()
        for e in outgoing[current]:
            if e.target not in seen:
                seen.add(e.target)
                stack.append(e.target)
    orphans = sorted(set(ids) - seen)
    if orphans:
        raise ProcessGraphError(
            f"unreachable shapes (they would never execute): {orphans}")

    # Every path must terminate.
    dead_ends = [
        n["id"] for n in nodes
        if not outgoing[n["id"]] and n["type"] not in TERMINAL_SHAPES
    ]
    if dead_ends:
        raise ProcessGraphError(
            f"shapes with no outgoing edge that are not terminal: {dead_ends}. "
            f"Documents reaching them would vanish with no diagnostic; add an "
            f"edge or a stop shape.")

    return order


def assign_layout(nodes: list[dict], edges: list[Edge],
                  order: list[str]) -> dict[str, tuple[int, int]]:
    """Longest-path levelling, then spread siblings vertically.

    Boomi ignores coordinates; humans do not. A generated process that opens
    as a legible left-to-right flow is one someone can actually review.
    """
    level: dict[str, int] = {n["id"]: 0 for n in nodes}
    outgoing: dict[str, list[Edge]] = defaultdict(list)
    for e in edges:
        outgoing[e.source].append(e)

    for node_id in order:
        for e in outgoing[node_id]:
            level[e.target] = max(level[e.target], level[node_id] + 1)

    by_level: dict[int, list[str]] = defaultdict(list)
    for node_id in order:
        by_level[level[node_id]].append(node_id)

    coords: dict[str, tuple[int, int]] = {}
    for lvl, members in by_level.items():
        span = (len(members) - 1) * Layout.Y_SPACING
        top = Layout.Y_ORIGIN - span // 2
        for i, node_id in enumerate(members):
            coords[node_id] = (
                Layout.X_ORIGIN + lvl * Layout.X_SPACING,
                top + i * Layout.Y_SPACING,
            )
    return coords


def _ordered_edges(node: dict, edges: list[Edge]) -> list[Edge]:
    """Put a branching shape's edges in the order a human reads the canvas.

    This is COSMETIC. Branch selection is by <dragpoint identifier=>, not by
    position -- see BRANCH_IDENTIFIERS. Ordering still matters for the generated
    layout, because the first edge is drawn on the upper track and a reader
    expects the success path there.
    """
    order = BRANCH_EDGE_ORDER.get(node["type"])
    if not order:
        return edges
    return sorted(edges, key=lambda e: order.index(e.label)
                  if e.label in order else len(order))


# HOW BOOMI ACTUALLY PICKS A BRANCH
#
# Every branching shape declares its outgoing branches as NAMED keys, and the
# runtime resolves them through DragPoint.getIdentifier(). Read off the Atom:
#
#     CatchErrorsShape.NEXT_LIST = ["default", "error"]
#     DecisionShape.NEXT_LIST    = ["true", "false"]
#
# An earlier version of this module assumed the keys were positional and emitted
# no identifier at all. That does not fail: the component saves, the process
# deploys, and the branching shape executes and reports success -- having run
# NEITHER branch. A Try/Catch built that way logged "Shape executed successfully"
# and went straight to "Process execution completed normally", with the Couchbase
# write and the slot ack silently skipped. The process looked green while doing
# nothing at all, which is the worst failure mode available.
#
# So: emit the identifier, always, for anything that branches.
BRANCH_IDENTIFIERS = {
    ShapeType.DECISION: {"true": "true", "false": "false"},
    ShapeType.TRY_CATCH: {"try": "default", "catch": "error"},
}


# The track each labelled branch is drawn on. Cosmetic; see _ordered_edges.
BRANCH_EDGE_ORDER = {
    ShapeType.DECISION: ["true", "false"],
    ShapeType.TRY_CATCH: ["try", "catch"],
}


def build_process(name: str, nodes: list[dict], raw_edges: list[Any],
                  folder: str | None = None,
                  allow_simultaneous: bool = False,
                  enable_user_log: bool = True,
                  stop_if_zero_documents: bool = False) -> str:
    """Validate the DAG and emit the Process component XML."""
    nodes = [dict(n, type=shape_type(n["type"])) for n in nodes]
    edges = [Edge.parse(e) for e in raw_edges]
    order = validate_graph(nodes, edges)
    coords = assign_layout(nodes, edges, order)

    outgoing: dict[str, list[Edge]] = defaultdict(list)
    for e in edges:
        outgoing[e.source].append(e)

    attrs = {"type": ComponentType.PROCESS, "name": name}
    if folder:
        attrs["folderFullPath"] = folder
    root = ET.Element(f"{{{BNS}}}Component", attrs)

    obj = ET.SubElement(root, "object")
    # stopProcessingIfZeroDocuments is how Boomi expresses "there was nothing
    # to do, end quietly". It is a PROCESS attribute, not a shape: there is no
    # document-count operand for a decision, and modelling it as one produces a
    # decision with empty operands that saves happily and then fails at runtime
    # with "error parsing the properties of the Decision shape".
    proc = ET.SubElement(obj, "process", {
        "allowSimultaneous": str(allow_simultaneous).lower(),
        "enableUserLog": str(enable_user_log).lower(),
        "stopProcessingIfZeroDocuments": str(stop_if_zero_documents).lower(),
    })
    shapes_el = ET.SubElement(proc, "shapes")

    by_id = {n["id"]: n for n in nodes}

    # Boomi names shapes shape1..shapeN, and that is not cosmetic. The Atom
    # resolves a LISTENER process's connection and operation by looking up the
    # component references literally keyed "shape1.connection" and
    # "shape1.operation" -- see ConnectorServerManager. A start shape named
    # anything else makes those lookups return null, and the listener refuses
    # to start with "due to missing operation null", naming neither the shape
    # nor the key. The manifest's node id is kept as the userlabel so the
    # generated canvas still reads the way the manifest does.
    shape_names = {node_id: f"shape{i}" for i, node_id in enumerate(order, start=1)}

    for node_id in order:
        node = by_id[node_id]
        x, y = coords[node_id]
        shape_el = ET.SubElement(shapes_el, "shape", {
            "name": shape_names[node_id],
            "shapetype": node["type"],
            "userlabel": node_id,
            "x": str(x),
            "y": str(y),
        })

        # <configuration> is mandatory and must come first, even for a shape
        # that configures nothing -- omitting it makes the following
        # <dragpoints> the unexpected element, which is a confusing 400.
        cfg_el = ET.SubElement(shape_el, "configuration")
        _emit_configuration(cfg_el, node["type"], node.get("config") or {})

        # <dragpoints> is likewise always present, empty on terminal shapes.
        drag_el = ET.SubElement(shape_el, "dragpoints")
        identifiers = BRANCH_IDENTIFIERS.get(node["type"], {})
        for i, e in enumerate(_ordered_edges(node, outgoing[node_id]), start=1):
            x, y = coords[node_id]
            attrs = {
                "name": f"{shape_names[node_id]}.dragpoint{i}",
                "toShape": shape_names[e.target],
                "x": str(x + Layout.X_SPACING // 2),
                "y": str(y + 8),
            }
            if identifiers:
                # validate_graph has already proved every required label is
                # present, so a missing key here is a generator bug, not a
                # manifest one -- say so rather than emitting a silent no-op.
                if e.label not in identifiers:
                    raise ProcessGraphError(
                        f"shape '{node_id}' ({node['type']}) has an outgoing "
                        f"edge labelled {e.label!r}; expected one of "
                        f"{sorted(identifiers)}")
                attrs["identifier"] = identifiers[e.label]
            ET.SubElement(drag_el, "dragpoint", attrs)

    return ('<?xml version="1.0" encoding="UTF-8"?>\n'
            + ET.tostring(root, encoding="unicode"))


def _emit_configuration(parent: ET.Element, shape_kind: str,
                        config: dict[str, Any]) -> None:
    """Render a shape's <configuration> block.

    The block holds exactly ONE element and its name is the shape type, with
    one exception: a start shape carries <noaction/>. Everything below is the
    shape's own vocabulary, confirmed against a live account -- the schema is
    strict about both element names and attribute names, so anything not
    modelled here is dropped with a warning rather than guessed at.
    """
    element_name = CONFIG_ELEMENT_OVERRIDES.get(shape_kind, shape_kind)

    # A LISTENER process starts on a connector rather than on a schedule, and
    # its start shape carries <connectoraction> where a normal one carries
    # <noaction/>. That difference IS what makes the process a listener: it is
    # deployed once and runs continuously, with no execution to trigger.
    if shape_kind == ShapeType.START and config.get("connectionId"):
        element_name = ShapeType.CONNECTOR

    el = ET.SubElement(parent, element_name)

    emitter = (_emit_connectoraction
               if element_name == ShapeType.CONNECTOR
               else _SHAPE_EMITTERS.get(shape_kind))
    if emitter is not None:
        emitter(el, dict(config))
    return


def _unsupported(shape: str, keys) -> None:
    keys = sorted(k for k in keys)
    if keys:
        print(f"  warning: {shape} shape: Boomi's schema has nowhere to put "
              f"{keys}; emitted without them", file=sys.stderr)


def _emit_start(el: ET.Element, config: dict[str, Any]) -> None:
    """<noaction/> -- and it really does take no attributes.

    A schedule is NOT part of the process component. Boomi keeps it on the
    process+runtime pairing (Manage -> Process Schedules), so startType,
    schedule and cron have nowhere to go in this XML. They are not ignored,
    though: cli._apply_schedule() reads them off this node after deploying and
    writes them to the ProcessSchedules object. Nothing to warn about here.
    """
    config.pop("startType", None)
    config.pop("schedule", None)
    config.pop("cron", None)


def _emit_connectoraction(el: ET.Element, config: dict[str, Any]) -> None:
    parameters = config.pop("parameters", None)
    for attr in ("connectionId", "operationId", "actionType", "connectorType"):
        value = config.pop(attr, None)
        if value is not None:
            el.set(attr, str(value))
    _unsupported("connectoraction", config)
    if parameters:
        # A connector parameter is the same Parameter type a decision operand
        # and a Set Properties source use -- valueType plus a child element,
        # NOT a name/key pair.
        params_el = ET.SubElement(el, "parameters")
        for i, param in enumerate(parameters, start=1):
            _emit_parameter(params_el, "parametervalue",
                            _parameter_source(param), key=i)


def _parameter_source(param: dict[str, Any]) -> dict[str, Any]:
    """Normalize a manifest parameter onto the keys _emit_parameter reads."""
    source_type = param.get("sourceType", "static")
    value = param.get("sourceValue", "")
    if source_type == "dynamicProcessProperty":
        return {"fromDynamicProcessProperty": value}
    if source_type == "processProperty":
        return {"fromComponentId": value,
                "fromPropertyKey": param.get("propertyKey", 1)}
    return {"fromStatic": value}


def _emit_map(el: ET.Element, config: dict[str, Any]) -> None:
    map_id = config.pop("mapId", None)
    if map_id:
        el.set("mapId", str(map_id))
    _unsupported("map", config)


def _emit_decision(el: ET.Element, config: dict[str, Any]) -> None:
    """<decision comparison=> plus exactly two <decisionvalue> operands.

    The operand vocabulary is a fixed list of parameter types (profileelement,
    definedprocessparameter, staticparameter, ...). There is no "document
    count" operand -- that condition is the process-level
    stopProcessingIfZeroDocuments attribute, not a decision shape.
    """
    comparison = _COMPARISONS.get(config.pop("operator", "equals"))
    if comparison is None:
        raise ProcessGraphError(
            f"decision operator must be one of {sorted(_COMPARISONS)}")
    el.set("comparison", comparison)

    left = ET.SubElement(el, "decisionvalue", {"key": "1", "name": "left"})
    _emit_operand(left, config.pop("leftSourceType", None),
                  config.pop("leftValue", None))
    right = ET.SubElement(el, "decisionvalue", {"key": "2", "name": "right"})
    _emit_operand(right, config.pop("rightSourceType", "static"),
                  config.pop("rightValue", None))
    config.pop("operator", None)
    _unsupported("decision", config)


def _emit_operand(parent: ET.Element, source_type: str | None,
                  value: Any) -> None:
    """Emit one decision operand, or refuse.

    This used to warn and fall back to <staticparameter/> for an unrecognised
    source. That is worse than useless: Boomi's schema requires
    <staticparameter> to be COMPLETELY empty -- no attributes, no text, no
    children -- so the operand carried no value, the component saved happily,
    and the process failed at runtime with

        There was an error parsing the properties of the Decision shape.

    naming neither the shape nor the field. A generated process that cannot be
    represented correctly must fail here, where the manifest line is still in
    view, not in Process Reporting three deploys later.
    """
    kind = _OPERAND_TYPES.get(source_type or "static")
    if kind is None:
        raise ProcessGraphError(
            f"decision operand source '{source_type}' is not one of "
            f"{sorted(_OPERAND_TYPES)}. There is no document-count operand: "
            f"that condition is the process-level stopProcessingIfZeroDocuments "
            f"attribute, not a decision shape.")
    if kind == "definedprocessparameter":
        ET.SubElement(parent, kind, {"componentId": str(value)})
    elif kind == "profileelement":
        ET.SubElement(parent, kind, {"profileId": str(value)})
    else:
        # staticparameter takes no value in this schema, so a manifest that
        # supplies one is expressing something this generator cannot emit.
        if value not in (None, ""):
            raise ProcessGraphError(
                f"decision static operand cannot carry a value "
                f"({value!r}): Boomi's <staticparameter> must be empty. "
                f"Model the comparison with a process property or a profile "
                f"element instead.")
        ET.SubElement(parent, kind)


def _emit_documentproperties(el: ET.Element, config: dict[str, Any]) -> None:
    """Set Properties: one <documentproperty> per assignment.

    The TARGET is identified by propertyId -- DocumentPropertyShape looks that
    string up in a table of extractors, and an id it does not know produces
    "There was an error parsing the properties of the Document Properties
    shape", which names neither the property nor the id. "dynamicdocument" is
    the dynamic document property.

    The SOURCE is a <sourcevalues> list of Parameter elements, the same type a
    decision operand uses: valueType picks the kind, and the child element
    carries its arguments.
    """
    for i, prop in enumerate(config.pop("properties", []) or [], start=1):
        attrs = {
            "key": str(i),
            "propertyId": str(prop.get("propertyId", "dynamicdocument")),
            "persist": "true" if prop.get("persist") else "false",
            "shouldEncrypt": "false",
            "isTradingPartner": "false",
            "isDynamicCredential": "false",
        }
        target = (prop.get("toDynamicProcessProperty")
                  or prop.get("toDynamicDocumentProperty")
                  or prop.get("name"))
        if target:
            attrs["name"] = str(target)
            attrs["propertyName"] = str(target)
        prop_el = ET.SubElement(el, "documentproperty", attrs)

        values_el = ET.SubElement(prop_el, "sourcevalues")
        _emit_parameter(values_el, "parametervalue", prop)
    _unsupported("documentproperties", config)


def _emit_parameter(parent: ET.Element, tag: str, source: dict[str, Any],
                    key: int = 1) -> None:
    """One <parametervalue>/<decisionvalue>: valueType plus a child element."""
    component_id = source.get("fromComponentId")
    dynamic = source.get("fromDynamicProcessProperty")
    static = source.get("fromStatic")

    if component_id:
        param = ET.SubElement(parent, tag,
                              {"key": str(key), "valueType": "definedparameter"})
        ET.SubElement(param, "definedprocessparameter", {
            "componentId": str(component_id),
            # A Process Property component can define several properties;
            # boomictl emits exactly one, at key 1.
            "propertyKey": str(source.get("fromPropertyKey", 1)),
        })
    elif dynamic:
        param = ET.SubElement(parent, tag,
                              {"key": str(key), "valueType": "process"})
        ET.SubElement(param, "processparameter", {"processproperty": str(dynamic)})
    else:
        param = ET.SubElement(parent, tag,
                              {"key": str(key), "valueType": "static"})
        ET.SubElement(param, "staticparameter",
                      {"staticproperty": str(static or "")})


def _emit_dataprocess(el: ET.Element, config: dict[str, Any]) -> None:
    """Custom scripting steps. The script body is inline, in CDATA.

    <dataprocessscript componentId=> would point at a shared Custom Scripting
    component instead; inlining keeps integrations/scripts/ as the single source of
    truth, which is the whole point of the ${file:...} substitution.
    """
    for i, script in enumerate(config.pop("scripts", []) or [], start=1):
        step_el = ET.SubElement(el, "step", {"key": str(i)})
        # "groovy" is Groovy 1.8. The labs' scripts are Groovy 2.4, which is
        # "groovy2" -- and the symptom of getting it wrong is a compile error
        # naming a class that plainly exists ("unable to resolve class
        # groovy.json.JsonSlurper").
        script_el = ET.SubElement(step_el, "dataprocessscript", {
            "language": script.get("language", "groovy2"),
            "useComponent": "false",
            "combineDocs": "false",
            "useCache": "false"})
        body_el = ET.SubElement(script_el, "script")
        # Marker replaced with a real CDATA section during serialization,
        # because ElementTree cannot represent CDATA natively.
        body_el.text = f"@@CDATA_START@@{script['source']}@@CDATA_END@@"
    _unsupported("dataprocess", config)


def _emit_flowcontrol(el: ET.Element, config: dict[str, Any]) -> None:
    """Batching lives here, under names that do not look like batching.

    `chunks` is the documents-per-chunk count -- what a manifest naturally
    calls batchSize. `forEachCount` is the unrelated for-each split. Both are
    ints the runtime unboxes, so both are emitted even at their defaults.
    """
    chunks = config.pop("chunks", None)
    if chunks is None:
        chunks = config.pop("batchSize", 0)
    el.set("chunks", str(chunks or 0))
    el.set("forEachCount", str(config.pop("forEachCount", 0) or 0))
    el.set("chunkStyle", config.pop("chunkStyle", "threadOnly"))
    config.pop("combineDocuments", None)
    _unsupported("flowcontrol", config)


def _emit_catcherrors(el: ET.Element, config: dict[str, Any]) -> None:
    """<catcherrors retryCount= catchAll=>.

    Both are optional in the schema and neither is optional in practice:
    CatchErrorsShape.init does CatchErrors.getRetryCount().intValue(), so an
    absent retryCount is a NullPointerException at process startup.
    """
    el.set("retryCount", str(config.pop("retryCount", 0) or 0))
    el.set("catchAll", "true" if config.pop("catchAll", False) else "false")
    _unsupported("catcherrors", config)


def _emit_notify(el: ET.Element, config: dict[str, Any]) -> None:
    title = config.pop("title", None) or config.pop("level", None)
    if title:
        el.set("title", str(title))
    el.set("disableEvent", "true")
    el.set("enableUserLog", "false")
    el.set("perExecution", "false")
    # notifyMessage comes first, then its level -- the reverse order is a 400.
    message = config.pop("message", None)
    if message:
        ET.SubElement(el, "notifyMessage").text = str(message)
    level = config.pop("notifyLevel", None) or title or "info"
    ET.SubElement(el, "notifyMessageLevel").text = str(level)
    ET.SubElement(el, "notifyParameters")
    _unsupported("notify", config)


def _emit_stop(el: ET.Element, config: dict[str, Any]) -> None:
    el.set("continue", "true" if config.pop("continue", True) else "false")
    _unsupported("stop", config)


# Boomi spells these lowercase and joined up; a manifest reads better in
# camelCase, so both spellings resolve.
_COMPARISONS = {
    "equals": "equals", "notEquals": "notequals", "notequals": "notequals",
    "greaterThan": "greaterthan", "greaterthan": "greaterthan",
    "greaterThanEq": "greaterthaneq", "greaterthaneq": "greaterthaneq",
    "lessThan": "lessthan", "lessthan": "lessthan",
    "lessThanEq": "lessthaneq", "lessthaneq": "lessthaneq",
    "regex": "regex", "wildcard": "wildcard",
}

# Decision operands: manifest source type -> the element Boomi expects.
_OPERAND_TYPES = {
    "static": "staticparameter",
    "processProperty": "definedprocessparameter",
    "dynamicProcessProperty": "processparameter",
    "profileElement": "profileelement",
    "currentDate": "dateparameter",
}

_SHAPE_EMITTERS = {
    ShapeType.START: _emit_start,
    ShapeType.STOP: _emit_stop,
    ShapeType.CONNECTOR: _emit_connectoraction,
    ShapeType.MAP: _emit_map,
    ShapeType.DECISION: _emit_decision,
    ShapeType.SET_PROPERTIES: _emit_documentproperties,
    ShapeType.DATA_PROCESS: _emit_dataprocess,
    ShapeType.FLOW_CONTROL: _emit_flowcontrol,
    ShapeType.TRY_CATCH: _emit_catcherrors,
    ShapeType.NOTIFY: _emit_notify,
}


def finalize_cdata(xml_text: str) -> str:
    """Convert CDATA markers into real sections.

    ElementTree escapes everything it writes, which would turn a Groovy `<`
    into `&lt;` inside the script body -- a shape that saves cleanly and
    throws at runtime. So scripts are marked, then unescaped here.
    """
    import html
    import re

    def restore(match: re.Match) -> str:
        body = html.unescape(match.group(1))
        # ]]> would close the section early; split and reopen around it.
        body = body.replace("]]>", "]]]]><![CDATA[>")
        return f"<![CDATA[{body}]]>"

    return re.sub(r"@@CDATA_START@@(.*?)@@CDATA_END@@", restore,
                  xml_text, flags=re.DOTALL)

# ---------------------------------------------------------------- extensions


class ProcessOverrideError(ValueError):
    """The manifest asked for something the process cannot express."""


class ProcessOverrideNotReady(ProcessOverrideError):
    """The platform has not generated the extensibility scaffold yet.

    Not a manifest error. Boomi populates <bns:processOverrides> only when the
    process is saved through the UI; a REST create leaves it empty. So the very
    first apply of a manifest that declares `extensions` legitimately has
    nothing to flip, and must carry on rather than fail the whole run.
    """


def set_overrideable(component_xml: str,
                     wanted: dict[str, list[str]]) -> tuple[str, dict[str, list[str]]]:
    """Mark connection fields extensible on a process component.

    `wanted` maps a CONNECTION COMPONENT ID to the field ids that should become
    environment extensions, e.g. {"ada78e94-...": ["url", "username"]}.

    Why this reads the server's XML instead of generating it
    -------------------------------------------------------
    Extensibility lives on the PROCESS, in <bns:processOverrides>, and the
    entry for every field looks like:

        <field id="url" label="Connection URL" overrideable="true"
               xpath="GenericConnectionConfig/field[@id='url']/@value"/>

    Boomi requires all four attributes. `label` and `xpath` come from the
    connector's descriptor -- data this tool does not have and cannot invent.
    The platform DOES populate the whole scaffold itself (every field, with
    overrideable="false") when the process is saved, so the reliable move is:
    save the process, read the component back, and flip the flags. Sending a
    hand-built <field id="url"/> is accepted with HTTP 200 and then silently
    DISCARDED -- the wrapper persists, the ConnectionOverride does not.

    Returns the patched XML and a report of {connectionId: [fields flipped]}.
    """
    report: dict[str, list[str]] = {}
    out = component_xml

    for conn_id, fields in wanted.items():
        start = out.find(f'<ConnectionOverride id="{conn_id}">')
        if start == -1:
            raise ProcessOverrideNotReady(
                f"connection {conn_id} has no ConnectionOverride block yet. "
                f"Boomi generates that scaffold when the process is saved in "
                f"the UI; a REST create leaves it empty. Open the process once "
                f"(Extensions -> Connection Settings) and re-run, or transplant "
                f"the descriptors from a process that already has them.")
        end = out.find("</ConnectionOverride>", start) + len("</ConnectionOverride>")
        block = out[start:end]

        flipped = []
        for fid in fields:
            # Only the overrideable attribute changes; label and xpath are the
            # platform's and must survive untouched.
            pattern = (r'(<field id="%s"(?:\s+label="[^"]*")?\s+overrideable=")'
                       r'false(")' % re.escape(fid))
            block, n = re.subn(pattern, r'\1true\2', block)
            if n:
                flipped.append(fid)
            elif f'<field id="{fid}"' not in block:
                known = re.findall(r'<field id="([^"]+)"', block)
                raise ProcessOverrideError(
                    f"connection {conn_id} has no field '{fid}'. "
                    f"Available: {known}")
            # already true -> nothing to do, and not an error

        out = out[:start] + block + out[end:]
        report[conn_id] = flipped

    return out, report


def preserve_overrides(server_xml: str, generated_xml: str) -> str:
    """Carry the platform's <bns:processOverrides> block into a regenerated process.

    build_process() emits shapes and an empty overrides block, because the
    scaffold cannot be synthesised: each <field> needs a `label` and an
    `xpath` that are specific to the connector
    (`HttpSettings/@url` for HTTP, `GenericConnectionConfig/field[@id='url']/@value`
    for Database v2), and those come from the connector descriptor.

    Only a save from the Boomi UI generates that scaffold -- a REST create or
    update leaves <bns:processOverrides/> empty. So updating a process through
    this tool without this step DELETES every extensibility flag someone set
    in the UI, silently, and the fields vanish from Environment Extensions on
    the next deploy.

    Splices the server's block into the freshly generated XML when the server
    has one. Returns generated_xml unchanged otherwise.
    """
    start = server_xml.find("<bns:processOverrides")
    if start == -1:
        return generated_xml
    # Self-closing (no scaffold yet) -- nothing worth carrying over.
    if server_xml[start:start + 40].startswith("<bns:processOverrides/>"):
        return generated_xml
    end = server_xml.find("</bns:processOverrides>", start)
    if end == -1:
        return generated_xml
    block = server_xml[start:end + len("</bns:processOverrides>")]

    if "<bns:processOverrides/>" in generated_xml:
        return generated_xml.replace("<bns:processOverrides/>", block)
    if "</bns:Component>" in generated_xml:
        return generated_xml.replace("</bns:Component>", block + "</bns:Component>")
    return generated_xml


def topology(component_xml: str) -> dict[str, list[str]]:
    """The shape graph of a process component, as {labels, types}.

    Deliberately ignores coordinates, ids and configuration: this is for
    answering "is this the same process?", not "is it identical?".
    """
    return {
        "labels": re.findall(r'userlabel="([^"]*)"', component_xml),
        "types": sorted(set(re.findall(r'shapetype="([a-z]+)"', component_xml))),
    }


def topology_drift(server_xml: str, generated_xml: str) -> str | None:
    """Describe how a regenerated process differs in shape from the live one.

    Returns None when the shape graphs match, otherwise a human-readable
    summary. boomictl matches an existing component BY NAME, so two manifests
    that declare the same process name silently overwrite each other -- and
    the loser is a process whose shapes were replaced wholesale. That has
    happened, and it surfaced only later as

        There was an error parsing the properties of the Decision shape.

    which names neither the manifest nor the shape that was added.
    """
    was, now = topology(server_xml), topology(generated_xml)
    if was == now:
        return None

    bits = []
    added = [t for t in now["types"] if t not in was["types"]]
    removed = [t for t in was["types"] if t not in now["types"]]
    if added:
        bits.append(f"adds shape types {added}")
    if removed:
        bits.append(f"removes shape types {removed}")

    gone = [l for l in was["labels"] if l not in now["labels"]]
    new = [l for l in now["labels"] if l not in was["labels"]]
    if gone:
        bits.append(f"drops shapes {gone[:8]}")
    if new:
        bits.append(f"adds shapes {new[:8]}")
    if not bits:
        bits.append(f"reorders shapes ({len(was['labels'])} -> {len(now['labels'])})")
    return "; ".join(bits)

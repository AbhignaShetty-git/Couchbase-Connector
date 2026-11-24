"""Generate Profile components.

A Profile describes the SHAPE of a document. A Map connects two of them, so
you cannot generate a Map without first generating its source and destination
profiles -- which is why this module exists before maps.py.

Two kinds matter for the CDC pipeline:

    Database profile  the column list a Database GET operation returns
    JSON profile      the document shape written to Couchbase
"""

from __future__ import annotations

import xml.etree.ElementTree as ET
from typing import Any

from .schema import (BNS, DB_STATEMENT_TYPES, ComponentType, DataType,
                     db_data_type, json_data_type)

ET.register_namespace("bns", BNS)


def _component(component_type: str, name: str, folder: str | None,
               component_id: str | None = None) -> ET.Element:
    attrs = {"type": component_type, "name": name}
    if folder:
        attrs["folderFullPath"] = folder
    if component_id:
        attrs["componentId"] = component_id
    return ET.Element(f"{{{BNS}}}Component", attrs)


def _object(root: ET.Element) -> ET.Element:
    """The component payload wrapper.

    It is bns-qualified. An unqualified <object> slips past the envelope's
    xs:any wildcard and the inner payload still validates, so the mistake
    survives all the way to a component that saves and then behaves oddly.
    """
    return ET.SubElement(root, f"{{{BNS}}}object")


def _serialize(root: ET.Element) -> str:
    return ('<?xml version="1.0" encoding="UTF-8"?>\n'
            + ET.tostring(root, encoding="unicode"))


# --------------------------------------------------------------- DB profile

def database_profile(name: str, columns: list[dict[str, str]],
                     folder: str | None = None,
                     statement_type: str = "select",
                     sql: str = "",
                     table: str | None = None) -> str:
    """A Database profile: the record layout of a query result.

    columns: [{"name": "id", "type": "number"}, ...]

    The element order here mirrors the query's SELECT list. Boomi maps result
    columns positionally as well as by name, so reordering this list without
    reordering the SQL silently shifts every value one column across -- a
    failure that produces plausible-looking garbage rather than an error. That
    position is what the `key` attribute carries, and it is 1-based.

    DBFields/DBParameters/DBConditions/sql is a SEQUENCE, not a choice: all
    four must be present even when three of them are empty.
    """
    if statement_type not in DB_STATEMENT_TYPES:
        raise ValueError(
            f"statementType '{statement_type}' is not one of "
            f"{sorted(DB_STATEMENT_TYPES)}")

    root = _component(ComponentType.PROFILE_DB, name, folder)
    obj = _object(root)
    profile = ET.SubElement(obj, "DatabaseProfile")

    props = ET.SubElement(profile, "ProfileProperties")
    ET.SubElement(props, "DatabaseGeneralInfo")

    elements = ET.SubElement(profile, "DataElements")
    stmt_attrs = {"name": name, "statementType": statement_type,
                  "key": str(_DB_STATEMENT_KEY)}
    if table:
        stmt_attrs["tableName"] = table
    statement = ET.SubElement(elements, "DBStatement", stmt_attrs)

    fields = ET.SubElement(statement, "DBFields", {
        "key": str(_DB_FIELDS_KEY), "name": "Fields",
        "isNode": "true", "isMappable": "false", "type": "result_set"})
    for column_key, col in zip(_db_column_keys(columns), columns):
        ET.SubElement(fields, "DatabaseElement", {
            "name": col["name"],
            "dataType": db_data_type(col.get("type", DataType.CHARACTER),
                                     col["name"]),
            "key": str(column_key),
            # See _UNBOXED_ATTRIBUTES below: these are not optional in
            # practice, whatever the schema says.
            "isNode": "true",
            "isMappable": "true",
            "mandatory": "false",
            "enforceUnique": "false",
        })

    # Required by the schema even when empty -- and each needs its own key,
    # for the same reason DBStatement does.
    ET.SubElement(statement, "DBParameters", {"key": str(_DB_PARAMETERS_KEY)})
    ET.SubElement(statement, "DBConditions", {"key": str(_DB_CONDITIONS_KEY)})
    sql_el = ET.SubElement(statement, "sql")
    if sql:
        sql_el.text = sql

    # DatabaseProfile's third child is an xs:any bound to tagLists.
    ET.SubElement(profile, "tagLists")
    return _serialize(root)


# Every profile node carries an integer `key`, and the Atom unboxes it without
# a null check:
#
#     DBDataParserHandlerV1.addStatement ->  DBStatement.getKey().intValue()
#
# The XSD marks key optional and the Component API accepts its absence, so a
# profile with no keys saves happily and then takes down process startup with a
# bare NullPointerException naming nothing. The containers get their keys here;
# the columns get theirs after, so the two can never overlap.
# ATTRIBUTES THAT ARE OPTIONAL IN THE SCHEMA AND MANDATORY IN PRACTICE
#
# The Atom unmarshals component XML WITHOUT the schema, so xs:default never
# fires, and it then unboxes the results with no null check:
#
#     DBStatement.getKey().intValue()                 <- addStatement
#     DatabaseElement.isEnforceUnique().booleanValue()<- insertFieldsElement
#
# An absent attribute is therefore a NullPointerException during process
# startup -- not a 400, and not a message naming the attribute. The rule for
# this generator is: if the runtime can unbox it, emit it explicitly, even
# when the schema says it is optional or gives it a default.
_DB_STATEMENT_KEY = 1
_DB_FIELDS_KEY = 2
_DB_PARAMETERS_KEY = 3
_DB_CONDITIONS_KEY = 4
_DB_FIRST_COLUMN_KEY = 5


def _db_column_keys(columns: list[dict[str, str]]) -> list[int]:
    return [_DB_FIRST_COLUMN_KEY + i for i in range(len(columns))]


# ------------------------------------------------------------- JSON profile

def json_profile(name: str, fields: dict[str, Any],
                 folder: str | None = None,
                 root_name: str = "Root") -> str:
    """A JSON profile from a nested field definition.

    fields is a nested dict. A leaf is a type string; a dict is an object:

        {
          "key": "character",
          "value": {
            "id": "number",
            "_meta": {"src": "character", "lsn": "number"},
          },
        }

    Arrays: wrap the element type in a one-item list, e.g. {"items": ["character"]}.
    Boomi profiles are strict about arrays -- an element defined as an object
    will reject an array at runtime -- so this distinction is load-bearing.

    EVERY node carries an integer key, containers included. JSONDataParser
    unboxes JSONObject.getKey(), JSONArray.getKey() and JSONValue.getKey()
    with no null check, so a container without one is a NullPointerException
    while the Map shape initialises. Keys come from _json_key_plan() so that
    json_profile_keys() can reproduce the same numbering without parsing the
    XML back.
    """
    plan = _json_key_plan(fields)

    root = _component(ComponentType.PROFILE_JSON, name, folder)
    obj = _object(root)
    profile = ET.SubElement(obj, "JSONProfile")
    ET.SubElement(profile, "GeneratorConfig")

    elements = ET.SubElement(profile, "DataElements")
    root_el = ET.SubElement(elements, "JSONRootValue",
                            _json_value_attrs(root_name, DataType.CHARACTER,
                                              plan[("value", "")]))
    _emit_json_fields(root_el, fields, "", plan)

    ET.SubElement(profile, "tagLists")
    return _serialize(root)


def _json_value_attrs(name: str, data_type: str, key: int) -> dict[str, str]:
    """A JSONValue node, with every attribute the parser unboxes."""
    return {
        "name": name,
        "dataType": data_type,
        "key": str(key),
        "isNode": "true",
        "isMappable": "true",
        "validateData": "false",
        "required": "false",
        "allowEmpty": "false",
    }


def _json_container_attrs(name: str, key: int) -> dict[str, str]:
    return {"name": name, "key": str(key),
            "isNode": "true", "isMappable": "false"}


def _emit_json_fields(parent: ET.Element, fields: dict[str, Any],
                      prefix: str, plan: dict) -> None:
    """Attach a JSONObject of entries to `parent`.

    Every value node -- root, object entry, array element -- carries its own
    structure as a child JSONObject/JSONArray, so this is uniform recursion.
    """
    container = ET.SubElement(
        parent, "JSONObject",
        _json_container_attrs(prefix.rsplit("/", 1)[-1] or "Root",
                              plan[("object", prefix)]))

    for field_name, spec in fields.items():
        path = f"{prefix}/{field_name}" if prefix else field_name
        if isinstance(spec, dict):
            node = ET.SubElement(container, "JSONObjectEntry",
                                 _json_value_attrs(field_name,
                                                   DataType.CHARACTER,
                                                   plan[("value", path)]))
            _emit_json_fields(node, spec, path, plan)
        elif isinstance(spec, list):
            node = ET.SubElement(container, "JSONObjectEntry",
                                 _json_value_attrs(field_name,
                                                   DataType.CHARACTER,
                                                   plan[("value", path)]))
            array = ET.SubElement(
                node, "JSONArray",
                _json_container_attrs(field_name, plan[("array", path)]))
            inner = spec[0] if spec else DataType.CHARACTER
            item_path = f"{path}/item"
            item_type = (DataType.CHARACTER if isinstance(inner, dict)
                         else json_data_type(str(inner), field_name))
            item = ET.SubElement(
                array, "JSONArrayElement",
                dict(_json_value_attrs("item", item_type,
                                       plan[("value", item_path)]),
                     minOccurs="0", maxOccurs="-1",
                     loopingOption="occurrence"))
            if isinstance(inner, dict):
                _emit_json_fields(item, inner, item_path, plan)
        else:
            ET.SubElement(container, "JSONObjectEntry",
                          _json_value_attrs(
                              field_name,
                              json_data_type(str(spec), field_name),
                              plan[("value", path)]))


def _json_key_plan(fields: dict[str, Any]) -> dict[tuple[str, str], int]:
    """(kind, path) -> key, in the exact order json_profile() emits nodes.

    One allocator for both the XML and the path->key lookup a Map needs.
    Deriving them separately is how the two silently drift and every wire in
    the map lands one field across.
    """
    order: list[tuple[str, str]] = [("value", "")]

    def walk(subtree: dict[str, Any], prefix: str) -> None:
        order.append(("object", prefix))
        for field_name, spec in subtree.items():
            path = f"{prefix}/{field_name}" if prefix else field_name
            order.append(("value", path))
            if isinstance(spec, dict):
                walk(spec, path)
            elif isinstance(spec, list):
                order.append(("array", path))
                item_path = f"{path}/item"
                order.append(("value", item_path))
                inner = spec[0] if spec else DataType.CHARACTER
                if isinstance(inner, dict):
                    walk(inner, item_path)

    walk(fields, "")
    return {node: i for i, node in enumerate(order, start=1)}


def json_profile_keys(fields: dict[str, Any]) -> dict[str, int]:
    """Leaf/branch path -> the `key` json_profile() assigned it.

    Branch paths are included: Boomi lets you map to an object node, and a
    caller validating a destination path needs to see it either way.
    """
    return {path: key for (kind, path), key in _json_key_plan(fields).items()
            if kind == "value" and path}


def db_profile_keys(columns: list[dict[str, str]]) -> dict[str, int]:
    """Column name -> the `key` database_profile() assigned it.

    A Map addresses profile elements by this integer, never by name, so the
    two functions have to agree on the numbering. Keeping the rule in one
    place (1-based, in declaration order) is what makes that safe.
    """
    return {col["name"]: key
            for col, key in zip(columns, _db_column_keys(columns))}


def json_paths(fields: dict[str, Any], prefix: str = "") -> list[str]:
    """Every leaf path in a JSON profile, e.g. 'value/_meta/lsn'.

    Used to validate map targets: a typo in a destination path would otherwise
    produce a map that saves fine and drops the field at runtime.
    """
    out: list[str] = []
    for field_name, spec in fields.items():
        path = f"{prefix}/{field_name}" if prefix else field_name
        if isinstance(spec, dict):
            out.extend(json_paths(spec, path))
        elif isinstance(spec, list) and spec and isinstance(spec[0], dict):
            out.extend(json_paths(spec[0], f"{path}/item"))
        else:
            out.append(path)
    return out

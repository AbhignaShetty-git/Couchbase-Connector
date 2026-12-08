"""Build Boomi component XML.

READ THIS BEFORE EXTENDING -- it explains a deliberate limitation.

Boomi components fall into two groups for automation purposes:

  GENERATED (this module builds the XML from scratch)
    Connection, Operation, Process Property, Custom Library
    -> small, flat, stable schemas. Safe to synthesize.

  TEMPLATED (this module parameterizes XML you exported from a real account)
    Process, Map, Profile
    -> a Process is a SHAPE GRAPH: every shape carries x/y canvas coordinates,
       dragpoints, and a configuration block whose schema differs per shape
       type. Maps carry function graphs. Profiles carry nested element trees.
       These are large, undocumented in full, and drift between platform
       releases.

Fabricating Process XML blind is how you get a component that imports without
error and then behaves subtly wrong -- the worst failure mode available. So we
do not do it. Instead:

  1. Build ONE process by hand in the UI (docs/boomi-ui-walkthrough.md),
     or start from templates/ in this directory.
  2. `boomictl export <componentId>` pulls its XML down.
  3. Parameterize the bits that vary (names, connection IDs, SQL, scripts).
  4. `boomictl apply` POSTs the result.

That is a one-time UI visit to seed a template, after which everything is
scriptable and reviewable in git. For an engineer who dislikes the UI, that is
a far better trade than a generator that lies to them.
"""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from typing import Any

from .schema import process_property_type

BNS = "http://api.platform.boomi.com/"
ET.register_namespace("bns", BNS)


def _el(parent: ET.Element | None, tag: str, **attrs: str) -> ET.Element:
    """Create an element, dropping None-valued attributes."""
    clean = {k: str(v) for k, v in attrs.items() if v is not None}
    if parent is None:
        return ET.Element(tag, clean)
    return ET.SubElement(parent, tag, clean)


def _root(component_type: str, name: str, folder_path: str | None,
          sub_type: str | None = None, component_id: str | None = None,
          branch_id: str | None = None) -> ET.Element:
    """The <bns:Component> envelope every component shares."""
    attrs: dict[str, Any] = {
        "type": component_type,
        "name": name,
    }
    if sub_type:
        attrs["subType"] = sub_type
    if folder_path:
        attrs["folderFullPath"] = folder_path
    if component_id:
        attrs["componentId"] = component_id
    if branch_id:
        attrs["branchId"] = branch_id
    return _el(None, f"{{{BNS}}}Component", **attrs)


def to_xml(root: ET.Element) -> str:
    """Serialize with an XML declaration, as the API expects."""
    body = ET.tostring(root, encoding="unicode")
    return '<?xml version="1.0" encoding="UTF-8"?>\n' + body


# --------------------------------------------------------------- generated

def connection(name: str, connector_type: str, fields: dict | list,
               folder_path: str | None = None,
               component_id: str | None = None,
               branch_id: str | None = None) -> str:
    """A Connection component: WHERE and WHO.

    SCHEMA CONFIRMED against a live account (2026-08-25). Two things are not
    what you would guess, and both were wrong in the first version:

    1. Fields are NOT child elements named after the field. They are uniform
       <field> elements carrying id/type/value ATTRIBUTES, wrapped in a
       <GenericConnectionConfig> element:

           <object>
             <GenericConnectionConfig>
               <field id="url" type="string" value="jdbc:postgresql://..."/>
             </GenericConnectionConfig>
           </object>

    2. subType is NOT a friendly name like "database". It is the connector's
       opaque published ID, e.g. "officialboomi-X3979C-dbv2da-prod". These
       differ per connector and per account entitlement, so they cannot be
       hardcoded -- list them with `boomictl connectors`.

    `fields` accepts either form:
        {"url": "jdbc:..."}                               type inferred
        [{"id": "url", "type": "string", "value": "..."}]  explicit
    """
    root = _root("connector-settings", name, folder_path,
                 sub_type=connector_type, component_id=component_id,
                 branch_id=branch_id)
    obj = _el(root, "object")

    builder = _CONNECTION_BUILDERS.get(connector_type)
    if builder is not None:
        builder(obj, _normalize_fields(fields))
        return to_xml(root)

    config = _el(obj, "GenericConnectionConfig")
    for entry in _normalize_fields(fields):
        _el(config, "field",
            id=entry["id"], type=entry["type"], value=entry["value"])
    return to_xml(root)


# ------------------------------------------------- per-connector schemas
#
# The uniform <GenericConnectionConfig><field id=.../></> shape is what the
# SDK-published connectors (the "officialboomi-..." subTypes) use. The
# built-in connectors predate it and each has its own element vocabulary --
# Boomi validates against a different schema depending on subType, so the
# generic shape comes back as "Cannot find the declaration of element
# 'GenericConnectionConfig'". Anything not listed here gets the generic shape.

_HTTP_AUTH_TYPES = {"NONE", "BASIC", "PASSWORD_DIGEST", "CUSTOM", "OAUTH",
                    "OAUTH2", "AWSV4", "NETWORK_AUTHENTICATION"}

# Manifest field id -> where it lands in the HTTP connector's own schema.
_HTTP_FIELD_ALIASES = {
    "authType": "authenticationType",
    "username": "user",
    "baseUrl": "url",
}


def _http_connection(obj: ET.Element, entries: list[dict[str, str]]) -> None:
    """<HttpSettings> instead of <GenericConnectionConfig>.

    url/authenticationType/cookieScope/connectTimeout/readTimeout are
    ATTRIBUTES on HttpSettings; the credentials are a child <AuthSettings>.
    OAuthSettings and SSLOptions are required even when empty.
    """
    by_id = {_HTTP_FIELD_ALIASES.get(e["id"], e["id"]): e["value"]
             for e in entries}

    settings_attrs = {}
    for attr in ("url", "authenticationType", "cookieScope",
                 "connectTimeout", "readTimeout"):
        if by_id.get(attr):
            settings_attrs[attr] = by_id[attr]

    auth_type = settings_attrs.get("authenticationType")
    if auth_type and auth_type not in _HTTP_AUTH_TYPES:
        raise ValueError(
            f"HTTP connection: authenticationType '{auth_type}' is not one of "
            f"{sorted(_HTTP_AUTH_TYPES)}")

    settings = _el(obj, "HttpSettings", **settings_attrs)

    auth_attrs = {}
    if by_id.get("user"):
        auth_attrs["user"] = by_id["user"]
    if by_id.get("password"):
        auth_attrs["password"] = by_id["password"]
    _el(settings, "AuthSettings", **auth_attrs)

    # Required by the schema even when unused -- and SSLOptions needs its
    # booleans spelled out: `clientauth` has no default in http-settings.xsd
    # and BaseHttpAction.initializeSSLOptions unboxes it, so an empty
    # <SSLOptions/> is a NullPointerException on the first request.
    _el(settings, "OAuthSettings")
    _el(settings, "SSLOptions", clientauth="false", trustServerCert="false")


_CONNECTION_BUILDERS = {
    "http": _http_connection,
}


_PASSWORD_HINTS = ("password", "secret", "token", "passphrase")


def _normalize_fields(fields: dict | list) -> list[dict[str, str]]:
    """Accept the shorthand dict form or the explicit list form.

    Type inference is deliberately conservative: only booleans, integers and
    password-ish names are special-cased, everything else is a string. Getting
    this wrong is silent -- Boomi stores the value and the connector misreads
    it at runtime -- so when in doubt the explicit list form wins.
    """
    if isinstance(fields, list):
        return [
            {
                "id": f["id"],
                "type": f.get("type", "string"),
                "value": str(f.get("value", "")),
            }
            for f in fields
        ]

    out: list[dict[str, str]] = []
    for key, value in fields.items():
        if isinstance(value, bool):
            ftype = "boolean"
            value = "true" if value else "false"
        elif isinstance(value, int):
            ftype = "integer"
        elif any(h in key.lower() for h in _PASSWORD_HINTS):
            ftype = "password"
        else:
            ftype = "string"
        out.append({"id": key, "type": ftype, "value": str(value)})
    return out


def operation(name: str, connector_type: str, action: str,
              fields: dict | list, folder_path: str | None = None,
              component_id: str | None = None,
              branch_id: str | None = None,
              custom_action: str | None = None,
              object_type: str | None = None,
              request_profile: str | None = None,
              response_profile: str | None = None,
              profile_type: str = "xml") -> str:
    """An Operation component: WHAT.

    CONFIRMED against Boomi's own operation.xsd, lifted off a running Atom
    (lib/model-component.jar). This one cannot be derived from the API: the
    Component endpoint declares <Operation>'s body as a lax wildcard, so it
    accepts ANY shape and 200s. The mistake only surfaces at runtime, as
    "Unexpected error occurred while initializing a shape ... NullPointerException
    at BaseConnector.loadConnectorOperationImpl" -- a stack trace with no
    mention of what was actually wrong.

    The real structure is a fixed five-part sequence, and the connector fields
    live two levels down rather than as direct children:

        <Operation>
          <Archiving/>
          <Configuration>
            <GenericOperationConfig operationType= customOperationType=>
              <field id= type= value=/> ...
              <Options>...</Options>
            </GenericOperationConfig>
          </Configuration>
          <Processing/>
          <Tracking/>
          <Caching/>
        </Operation>

    `action` is the SDK operation type (EXECUTE, CREATE, UPDATE, DELETE,
    UPSERT). Several connector actions share one type and are told apart by
    customOperationType -- the Database connector's GET is
    operationType="EXECUTE" customOperationType="GET". Read the pairs off the
    connector's own descriptor:

        connector-descriptor.xml -> <operation types= customTypeId=>
    """
    root = _root("connector-action", name, folder_path,
                 sub_type=connector_type, component_id=component_id,
                 branch_id=branch_id)
    obj = _el(root, "object")
    op = _el(obj, "Operation", returnData="true")

    _el(op, "Archiving", enabled="false")

    config = _el(op, "Configuration")

    builder = _OPERATION_BUILDERS.get(connector_type)
    if builder is not None:
        builder(config, action, _normalize_fields(fields),
                request_profile, response_profile)
        _el(op, "Processing")
        _el(op, "Tracking")
        _el(op, "Caching")
        return to_xml(root)

    sdk_type = _operation_type(action)
    cfg_attrs = {"operationType": sdk_type}
    # Several connector actions collapse onto one SDK type and are told apart
    # only by customOperationType -- GET and SEND are both EXECUTE.
    if custom_action or sdk_type != action.upper():
        cfg_attrs["customOperationType"] = custom_action or action.upper()
    if object_type:
        cfg_attrs["objectTypeId"] = object_type
    # The profiles a connector shape reads and writes. Without the response
    # profile the Atom has no shape to hand downstream and the map has
    # nothing to bind to.
    if request_profile:
        cfg_attrs["requestProfile"] = request_profile
        cfg_attrs["requestProfileType"] = profile_type
    if response_profile:
        cfg_attrs["responseProfile"] = response_profile
        cfg_attrs["responseProfileType"] = profile_type
    generic = _el(config, "GenericOperationConfig", **cfg_attrs)

    for entry in _normalize_fields(fields):
        _el(generic, "field",
            id=entry["id"], type=entry["type"], value=entry["value"])

    _empty_query_options(generic)

    # Required by the schema even when empty.
    _el(op, "Processing")
    _el(op, "Tracking")
    _el(op, "Caching")
    return to_xml(root)


# ------------------------------------------------- per-connector operations
#
# Same split as _CONNECTION_BUILDERS: the SDK connectors take
# <GenericOperationConfig>, the built-ins each have their own element. The
# Component API cannot tell you this -- <Operation>'s Configuration is a LAX
# wildcard, so it accepts the generic shape and 200s. The Atom then fails at
# runtime with a ClassCastException naming the type it actually wanted:
#
#   com.boomi.model.connector.GenericOperationConfig cannot be cast to
#   com.boomi.model.connector.http.HttpAction
#
# which is, in the end, the most useful error message in the whole exercise.

_HTTP_METHODS = {"GET", "POST", "PUT", "DELETE", "HEAD"}
_HTTP_PROFILE_TYPES = {"NONE", "JSON", "XML"}


def _http_operation(config: ET.Element, action: str,
                    entries: list[dict[str, str]],
                    request_profile: str | None,
                    response_profile: str | None) -> None:
    """<HttpSendAction> / <HttpGetAction>, per http-actions.xsd.

    requestHeaders, pathElements and responseHeaderMapping are all required in
    that order, even when empty. The resource path is not a field: it is a
    sequence of <element> entries under pathElements.
    """
    by_id = {e["id"]: e["value"] for e in entries}

    element_name = ("HttpGetAction" if action.upper() == "GET"
                    else "HttpSendAction")
    attrs: dict[str, str] = {}

    method = (by_id.get("method") or by_id.get("methodType") or "POST").upper()
    if method not in _HTTP_METHODS:
        raise ValueError(f"HTTP operation: methodType '{method}' is not one of "
                         f"{sorted(_HTTP_METHODS)}")
    attrs["methodType"] = method

    if by_id.get("contentType") or by_id.get("dataContentType"):
        attrs["dataContentType"] = (by_id.get("contentType")
                                    or by_id["dataContentType"])
    # NONE means "no profile", and with it Boomi hands the next shape nothing
    # -- the response body is dropped and a downstream assert sees an empty
    # document even though the call succeeded. JSON passes the body through
    # without needing a profile component.
    attrs["requestProfileType"] = by_id.get("requestProfileType", "JSON")
    attrs["responseProfileType"] = by_id.get("responseProfileType", "JSON")
    for name, value in (("requestProfile", request_profile),
                        ("responseProfile", response_profile)):
        if value:
            attrs[name] = value
    if element_name == "HttpSendAction":
        attrs["returnResponses"] = "true"
    attrs["returnErrors"] = "true"
    attrs["followRedirects"] = "true"

    action_el = _el(config, element_name, **attrs)

    _el(action_el, "requestHeaders")
    path_el = _el(action_el, "pathElements")
    resource = by_id.get("resourcePath") or by_id.get("path") or ""
    for i, segment in enumerate([p for p in resource.split("/") if p], start=1):
        _el(path_el, "element", name=segment, isVariable="false", key=str(i))
    _el(action_el, "responseHeaderMapping")


_OPERATION_BUILDERS = {
    "http": _http_operation,
}


# The SDK's own operation types. Anything else a connector exposes is one of
# these plus a customOperationType discriminator.
_SDK_OPERATION_TYPES = {"CREATE", "UPDATE", "DELETE", "UPSERT", "EXECUTE",
                        "GET", "QUERY"}

# Connector actions that are really EXECUTE underneath.
_EXECUTE_ALIASES = {"GET", "SEND", "STOREDPROCEDUREWRITE", "START_TRANSACTION",
                    "COMMIT_TRANSACTION", "ROLLBACK_TRANSACTION"}


def _operation_type(action: str) -> str:
    action = action.upper()
    if action in _EXECUTE_ALIASES:
        return "EXECUTE"
    return action


def _empty_query_options(parent: ET.Element) -> None:
    """<Options> is mandatory, and every one of its leaves has minOccurs=1.

    QueryOptions only means anything for QUERY-type operations, but the schema
    demands the whole skeleton regardless, down to one ConnectorField, one
    filter expression, one sort field and one input. Leaving any of them out
    is a 400 that names the missing leaf and nothing else.
    """
    options = _el(parent, "Options")
    query = _el(options, "QueryOptions")

    connector_object = _el(_el(query, "Fields"), "ConnectorObject")
    _el(_el(connector_object, "FieldList"), "ConnectorField")
    _el(_el(_el(connector_object, "Filter"), "ConnectorBaseFilter"),
        "ConnectorFilterExpression")
    _el(_el(connector_object, "Sorts"), "ConnectorSortField")

    _el(_el(query, "Inputs"), "Input", key="1")


def process_property(name: str, prop_name: str, data_type: str = "string",
                     default: str = "", persist: bool = True,
                     folder_path: str | None = None,
                     component_id: str | None = None,
                     branch_id: str | None = None,
                     help_text: str = "") -> str:
    """A Process Property component.

    The object root is <DefinedProcessProperties> -- not <ProcessProperty>,
    which is a different element used by ExecutionRequest to pass values in.
    Boomi's API reference names only the schema TYPE
    ("Component_DefinedProcessProperties"), never the element, so this one is
    worth writing down.

    Everything except `key` is a child ELEMENT, in a fixed order the schema
    enforces: helpText, label, type, defaultValue, allowedValues, persisted.
    The property's name lives in <label>.

    persist=True is what makes the value survive across executions. For the CDC
    watermark this is not optional: without it every run restarts at the
    default and reprocesses the entire source table.
    """
    root = _root("processproperty", name, folder_path,
                 component_id=component_id, branch_id=branch_id)
    obj = _el(root, "object")
    props = _el(obj, "DefinedProcessProperties")
    prop = _el(props, "definedProcessProperty", key="1")

    # Order is load-bearing; the schema is a sequence, not a choice.
    _el(prop, "helpText").text = help_text
    _el(prop, "label").text = prop_name
    _el(prop, "type").text = process_property_type(data_type, prop_name)
    _el(prop, "defaultValue").text = default
    _el(prop, "allowedValues")
    _el(prop, "persisted").text = "true" if persist else "false"
    return to_xml(root)


# --------------------------------------------------------------- templated

_PLACEHOLDER = re.compile(r"\$\{([A-Za-z0-9_]+)\}")
_CDATA = re.compile(r"<!\[CDATA\[.*?\]\]>", re.DOTALL)


class UnresolvedPlaceholder(KeyError):
    """A template referenced a variable the manifest did not supply."""


def render_template(xml_template: str, variables: dict[str, str]) -> str:
    """Substitute ${VAR} placeholders in exported component XML.

    Two subtleties, both of which produce silently-corrupt components if you
    get them wrong:

    1. CDATA IS NOT SUBSTITUTED. Groovy uses ${...} for its own string
       interpolation -- "order::${row.id}" is script syntax, not a template
       variable. Since scripts live inside <![CDATA[...]]>, we skip those
       regions entirely. Otherwise the renderer would demand a variable named
       "row.id" and refuse to run.

    2. VALUES INJECTED INTO CDATA ARE NOT XML-ESCAPED. That is the whole point
       of CDATA. Escaping a Groovy script on the way in would turn every < and
       & into &lt; and &amp; *inside* the script body, producing a shape that
       saves cleanly and throws at runtime.

    Unresolved placeholders raise rather than passing through, because a
    literal "${CONNECTION_ID}" in a live component is a component that saves
    fine and fails later.
    """
    cdata_spans = [m.span() for m in _CDATA.finditer(xml_template)]

    def in_cdata(pos: int) -> bool:
        return any(start <= pos < end for start, end in cdata_spans)

    missing: list[str] = []

    def sub(match: re.Match) -> str:
        if in_cdata(match.start()):
            return match.group(0)          # Groovy's, not ours.
        key = match.group(1)
        if key not in variables:
            missing.append(key)
            return match.group(0)
        return _xml_escape(str(variables[key]))

    rendered = _PLACEHOLDER.sub(sub, xml_template)
    if missing:
        raise UnresolvedPlaceholder(
            "template needs variables not in manifest: "
            + ", ".join(sorted(set(missing))))
    return _fill_cdata(rendered, variables)


def _fill_cdata(xml_text: str, variables: dict[str, str]) -> str:
    """Substitute placeholders that sit inside CDATA, without escaping.

    A CDATA section is only allowed to contain one thing it cannot represent:
    the literal sequence ]]>. If injected script content contains it, the
    section terminates early and the XML falls apart. We split and re-open the
    section around it, which is the standard workaround.
    """
    def fix_section(match: re.Match) -> str:
        section = match.group(0)

        def sub(inner: re.Match) -> str:
            key = inner.group(1)
            if key not in variables:
                return inner.group(0)      # Groovy interpolation; leave it.
            return str(variables[key]).replace("]]>", "]]]]><![CDATA[>")

        return _PLACEHOLDER.sub(sub, section)

    return _CDATA.sub(fix_section, xml_text)


def _xml_escape(value: str) -> str:
    """Escape for XML attribute/text context.

    Deliberately NOT applied to CDATA content -- see render_template.
    """
    return (value.replace("&", "&amp;")
                 .replace("<", "&lt;")
                 .replace(">", "&gt;")
                 .replace('"', "&quot;")
                 .replace("'", "&apos;"))


def placeholders_in(xml_template: str) -> set[str]:
    """List the variables a template expects. Used by `boomictl inspect`."""
    cdata_spans = [m.span() for m in _CDATA.finditer(xml_template)]
    return {
        m.group(1) for m in _PLACEHOLDER.finditer(xml_template)
        if not any(start <= m.start() < end for start, end in cdata_spans)
    }


_ACCOUNT_SPECIFIC = ("componentId", "version", "createdDate", "createdBy",
                     "modifiedDate", "modifiedBy", "currentVersion",
                     "deleted", "folderId", "branchId", "branchName")


def strip_ids(xml_text: str) -> str:
    """Remove account-specific IDs so an exported component becomes a template.

    componentId and version identify a component IN A SPECIFIC ACCOUNT. Leaving
    them in means a POST tries to update that exact component rather than
    create a new one -- which, pointed at a different account, is either a 404
    or a very surprising overwrite.
    """
    def scrub(match: re.Match) -> str:
        head, attrs, close = match.group(1), match.group(2), match.group(3)
        for attr in _ACCOUNT_SPECIFIC:
            attrs = re.sub(r'\s+%s="[^"]*"' % attr, "", attrs)
        return head + attrs + close

    return _COMPONENT_ROOT.sub(scrub, xml_text, count=1)


_COMPONENT_ROOT = re.compile(r"(<(?:\w+:)?Component\b)([^>]*?)(/?>)")
_COMPONENT_ID_ATTR = re.compile(r'\s+componentId="[^"]*"')


def with_component_id(xml_text: str, component_id: str) -> str:
    """Stamp componentId onto the component root, for UPDATE calls.

    Boomi rejects POST /Component/{id} unless the BODY also carries
    componentId="{id}":

        400  URL ID <guid> does not match Component ID null

    Done with a regex on the root tag rather than an ElementTree round-trip on
    purpose: re-serializing would destroy the CDATA sections holding Groovy,
    escaping every < and & inside the script body.
    """
    match = _COMPONENT_ROOT.search(xml_text)
    if not match:
        raise ValueError("could not find the <Component> root element")

    head, attrs, close = match.group(1), match.group(2), match.group(3)
    attrs = _COMPONENT_ID_ATTR.sub("", attrs)
    replacement = f'{head}{attrs} componentId="{component_id}"{close}'
    return xml_text[:match.start()] + replacement + xml_text[match.end():]


def component_id_of(response: str | dict) -> str | None:
    """Pull componentId out of an API response."""
    if isinstance(response, dict):
        return response.get("componentId")
    match = re.search(r'componentId="([^"]+)"', response or "")
    return match.group(1) if match else None

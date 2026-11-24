"""Every Boomi-specific string in one place.

WHY THIS MODULE EXISTS
----------------------
The Boomi component XML schema is not fully published. The type strings and
element names below are the tool's best understanding. When a live account
rejects something, the fix belongs HERE -- one edit, every generator picks it
up -- rather than scattered through five modules.

CALIBRATING AGAINST A REAL ACCOUNT
----------------------------------
Build one component of a given kind in the UI, then:

    python3 -m boomictl export <componentId> -o /tmp/real.xml
    python3 -m boomictl calibrate /tmp/real.xml

`calibrate` diffs the real XML against what this module would produce and
prints the exact constants to change. That turns "the schema is undocumented"
into a sixty-second feedback loop.
"""

from __future__ import annotations

# Namespace on every component envelope.
BNS = "http://api.platform.boomi.com/"


class ComponentType:
    """The `type` attribute on <bns:Component>."""

    CONNECTION = "connector-settings"
    OPERATION = "connector-action"
    PROCESS = "process"
    PROCESS_PROPERTY = "processproperty"
    MAP = "transform.map"
    MAP_FUNCTION = "transform.function"
    PROFILE_DB = "profile.db"
    PROFILE_JSON = "profile.json"
    PROFILE_XML = "profile.xml"
    PROFILE_FLATFILE = "profile.flatfile"
    CUSTOM_LIBRARY = "customlibrary"
    CERTIFICATE = "certificate"


class ShapeType:
    """The `shapetype` attribute on <shape>, inside a process.

    CONFIRMED against a live account: Boomi rejects anything outside
    SHAPE_TYPES below with a cvc-enumeration-valid error that prints the whole
    list, which is where this came from.
    """

    START = "start"
    STOP = "stop"
    CONNECTOR = "connectoraction"
    MAP = "map"
    DECISION = "decision"
    ROUTE = "route"
    BRANCH = "branch"
    TRY_CATCH = "catcherrors"
    DATA_PROCESS = "dataprocess"
    SET_PROPERTIES = "documentproperties"
    FLOW_CONTROL = "flowcontrol"
    NOTIFY = "notify"
    PROCESS_CALL = "processcall"
    MESSAGE = "message"
    RETURN_DOCUMENTS = "returndocuments"
    EXCEPTION = "exception"
    DOCUMENT_CACHE_LOAD = "doccacheload"
    DOCUMENT_CACHE_RETRIEVE = "doccacheretrieve"
    CLEANSE = "cleanse"
    BUSINESS_RULES = "businessrules"
    MERGE = "merge"
    PROGRAM_COMMAND = "programcmd"


SHAPE_TYPES = {
    "branch", "route", "documentproperties", "connectoraction",
    "tradingpartneraction", "merge", "start", "returndocuments",
    "flowcontrol", "decision", "exception", "notify", "message", "map",
    "note", "programexecution", "programcmd", "stop", "processcall",
    "dataprocess", "cleanse", "changedatacapture", "businessrules",
    "catcherrors", "doccacheload", "doccacheretrieve", "processroute",
    "doccacheremove", "aiagent",
}

# Names that read naturally in a manifest but are not what Boomi calls the
# shape. Both of these are what the UI shows you, which is exactly why they
# are the ones people write.
SHAPE_ALIASES = {
    "properties": ShapeType.SET_PROPERTIES,
    "setproperties": ShapeType.SET_PROPERTIES,
    "trycatch": ShapeType.TRY_CATCH,
    "try_catch": ShapeType.TRY_CATCH,
}


def shape_type(declared: str) -> str:
    """Normalize a manifest shape type, or say precisely what is wrong."""
    resolved = SHAPE_ALIASES.get(declared, declared)
    if resolved not in SHAPE_TYPES:
        raise ValueError(
            f"shape type '{declared}' is not one of {sorted(SHAPE_TYPES)}")
    return resolved


# The <configuration> block holds ONE element, and its name is the shape type
# -- with one exception: a plain start shape carries <noaction/>.
CONFIG_ELEMENT_OVERRIDES = {
    ShapeType.START: "noaction",
}


class DataType:
    """Profile field data types."""

    CHARACTER = "character"
    NUMBER = "number"
    DATETIME = "datetime"
    BOOLEAN = "boolean"
    CLOB = "clob"
    BLOB = "blob"


# The two profile kinds do NOT share a type vocabulary, which is the sort of
# thing you only find out from a 400. A Database profile has no boolean -- JDBC
# hands booleans back as characters -- and a JSON profile has no clob/blob.
DB_DATA_TYPES = {DataType.CHARACTER, DataType.NUMBER, DataType.DATETIME,
                 DataType.CLOB, DataType.BLOB}

JSON_DATA_TYPES = {DataType.BOOLEAN, DataType.CHARACTER, DataType.NUMBER,
                   DataType.DATETIME}

DB_STATEMENT_TYPES = {"select", "spread", "standardinsertupdatedelete",
                      "dynamicinsert", "spwrite", "dynamicupdate",
                      "dynamicdelete"}


def db_data_type(declared: str, field_name: str = "") -> str:
    """Map a manifest type onto what a Database profile actually accepts.

    `boolean` is the one that bites: it is a perfectly reasonable thing to
    write in a manifest, it is what the column is in Postgres, and Boomi
    rejects it outright for DB profiles. Downgrading to character matches what
    the JDBC driver hands back anyway.
    """
    if declared in DB_DATA_TYPES:
        return declared
    if declared == DataType.BOOLEAN:
        return DataType.CHARACTER
    raise ValueError(
        f"database profile field '{field_name or declared}': type "
        f"'{declared}' is not one of {sorted(DB_DATA_TYPES)}")


# A Process Property's type vocabulary is a third, smaller one again -- no
# `character`, and no `datetime`: a date-valued property is just `date`.
PROCESS_PROPERTY_TYPES = {"string", "number", "boolean", "date", "password"}

_PROCESS_PROPERTY_ALIASES = {
    "datetime": "date",
    "character": "string",
    "text": "string",
}


def process_property_type(declared: str, prop_name: str = "") -> str:
    resolved = _PROCESS_PROPERTY_ALIASES.get(declared, declared)
    if resolved not in PROCESS_PROPERTY_TYPES:
        raise ValueError(
            f"process property '{prop_name or declared}': type '{declared}' "
            f"is not one of {sorted(PROCESS_PROPERTY_TYPES)}")
    return resolved


def json_data_type(declared: str, field_name: str = "") -> str:
    if declared in JSON_DATA_TYPES:
        return declared
    raise ValueError(
        f"json profile field '{field_name or declared}': type '{declared}' "
        f"is not one of {sorted(JSON_DATA_TYPES)}")


class MapFunction:
    """Built-in Boomi map function types.

    CONFIRMED against a running Atom: FunctionFactory instantiates
    com.boomi.function.<category>.<type>, so a type name that is not a real
    class is a ClassNotFoundException while the Map shape initialises -- not a
    400, and not anything the Component API will warn you about. These are the
    class names that actually ship.

    Two that look plausible and are NOT here:

      UserDefined   an element in the map schema, but there is no
                    com.boomi.function.custom.UserDefined class. Custom logic
                    is a Scripting function.
      DateToEpoch   does not exist in any category. Use Scripting.
    """

    STRING_CONCAT = "StringConcat"
    STRING_APPEND = "StringAppend"
    STRING_PREPEND = "StringPrepend"
    STRING_REPLACE = "StringReplace"
    STRING_SPLIT = "StringSplit"
    STRING_REMOVE = "StringRemove"
    TO_UPPER = "String2Upper"
    TO_LOWER = "String2Lower"
    TRIM = "WhitespaceTrim"
    DATE_FORMAT = "DateFormat"
    CURRENT_DATE = "CurrentDate"
    NUMBER_FORMAT = "NumberFormat"
    MATH_ADD = "MathAdd"
    MATH_SUBTRACT = "MathSubtract"
    MATH_MULTIPLY = "MathMultiply"
    MATH_DIVIDE = "MathDivide"
    SEQUENTIAL_VALUE = "SequentialValue"
    LOOKUP_SIMPLE = "SimpleLookup"
    CROSS_REF_LOOKUP = "CrossRefLookup"
    DOCUMENT_CACHE_LOOKUP = "DocumentCacheLookup"
    SQL_LOOKUP = "SqlLookup"
    CONNECTOR_CALL = "ConnectorCall"
    SCRIPTING = "Scripting"
    PROPERTY_GET = "PropertyGet"
    PROPERTY_SET = "PropertySet"
    DEFINED_PROCESS_PROPERTY_GET = "DefinedProcessPropertyGet"
    DEFINED_PROCESS_PROPERTY_SET = "DefinedProcessPropertySet"
    DOCUMENT_PROPERTY_GET = "DocumentPropertyGet"
    DOCUMENT_PROPERTY_SET = "DocumentPropertySet"


# type -> the java package it lives in, which is what `category` must say.
MAP_FUNCTION_CATEGORIES = {
    "StringConcat": "string", "StringAppend": "string",
    "StringPrepend": "string", "StringReplace": "string",
    "StringSplit": "string", "StringRemove": "string",
    "String2Upper": "string", "String2Lower": "string",
    "WhitespaceTrim": "string", "LeftTrim": "string", "RightTrim": "string",
    "FormatFunction": "string",
    "DateFormat": "date", "CurrentDate": "date",
    "NumberFormat": "numeric", "MathAdd": "numeric",
    "MathSubtract": "numeric", "MathMultiply": "numeric",
    "MathDivide": "numeric", "MathAbs": "numeric", "MathCeil": "numeric",
    "MathFloor": "numeric", "MathPrecision": "numeric", "Count": "numeric",
    "Sum": "numeric", "SequentialValue": "numeric",
    "LineItemIncrement": "numeric",
    "SimpleLookup": "lookup", "CrossRefLookup": "lookup",
    "DocumentCacheLookup": "lookup",
    "SqlLookup": "database",
    "ConnectorCall": "connector",
    "Scripting": "scripting",
    "JapaneseCharacterConversion": "language",
    "PropertyGet": "processproperty", "PropertySet": "processproperty",
    "DefinedProcessPropertyGet": "processproperty",
    "DefinedProcessPropertySet": "processproperty",
    "DocumentPropertyGet": "processproperty",
    "DocumentPropertySet": "processproperty",
    "TradingPartnerSet": "processproperty",
}


def map_function_category(function_type: str) -> str:
    if function_type not in MAP_FUNCTION_CATEGORIES:
        raise ValueError(
            f"map function type '{function_type}' is not one of "
            f"{sorted(MAP_FUNCTION_CATEGORIES)}. The Atom resolves this to "
            f"com.boomi.function.<category>.<type>, so an invented name fails "
            f"at process startup with ClassNotFoundException, not at apply.")
    return MAP_FUNCTION_CATEGORIES[function_type]


# Layout constants for generated process canvases. Purely cosmetic -- Boomi
# does not care -- but a readable canvas is the difference between a process a
# human can review and one they cannot.
class Layout:
    X_SPACING = 176      # horizontal gap between DAG levels
    Y_SPACING = 112      # vertical gap between siblings in a level
    X_ORIGIN = 96
    Y_ORIGIN = 160


# Attribute/element names most likely to need correction after the first live
# call. Grouped so `calibrate` can report on them specifically.
LIKELY_TO_DRIFT = {
    "component_type_map": ComponentType.MAP,
    "component_type_profile_db": ComponentType.PROFILE_DB,
    "component_type_profile_json": ComponentType.PROFILE_JSON,
    "shape_setproperties": ShapeType.SET_PROPERTIES,
    "shape_dataprocess": ShapeType.DATA_PROCESS,
    "map_function_concat": MapFunction.STRING_CONCAT,
}


# ------------------------------------------------------------------ schedules
#
# Boomi does NOT use cron for process schedules. A Schedule entry is six
# independent fields, each taking a cron-ish value ("*", "0", "*/5", "1,15"):
#
#     minutes hours daysOfWeek daysOfMonth months years
#
# That is deliberately not a cron string, and translating one into the other is
# lossy in general -- a Quartz expression has a seconds field Boomi has no place
# for, and `?` has no equivalent. So a manifest states the six fields directly,
# and CRON_SHORTHAND covers only the handful of expressions whose translation is
# exact. Anything else is an error rather than an approximation: a schedule that
# is nearly right is worse than one that is refused, because nothing downstream
# will ever tell you it fires at the wrong time.
SCHEDULE_FIELDS = ("minutes", "hours", "daysOfWeek", "daysOfMonth",
                   "months", "years")

_EVERY = {f: "*" for f in SCHEDULE_FIELDS}

CRON_SHORTHAND = {
    # Quartz 6-field, seconds pinned to 0 -- the only forms with an exact
    # Boomi equivalent.
    "0 * * * * ?": dict(_EVERY),
    "0 0 * * * ?": dict(_EVERY, minutes="0"),
    "0 0/5 * * * ?": dict(_EVERY, minutes="0/5"),
    "0 0/15 * * * ?": dict(_EVERY, minutes="0/15"),
    "0 0/30 * * * ?": dict(_EVERY, minutes="0/30"),
    # 5-field unix cron
    "* * * * *": dict(_EVERY),
    "0 * * * *": dict(_EVERY, minutes="0"),
    "*/5 * * * *": dict(_EVERY, minutes="0/5"),
    "*/15 * * * *": dict(_EVERY, minutes="0/15"),
    "*/30 * * * *": dict(_EVERY, minutes="0/30"),
}


def schedule_entry(declared: dict | str) -> dict:
    """Normalize a manifest schedule into Boomi's six fields.

    Accepts either the six fields directly (authoritative) or one of the cron
    expressions in CRON_SHORTHAND.
    """
    if isinstance(declared, str):
        key = " ".join(declared.split())
        if key not in CRON_SHORTHAND:
            raise ValueError(
                f"cron '{declared}' has no exact Boomi equivalent. Boomi "
                f"schedules are six fields, not a cron string -- write them "
                f"out instead, e.g. "
                f'{{"minutes": "0/5", "hours": "*", "daysOfWeek": "*", '
                f'"daysOfMonth": "*", "months": "*", "years": "*"}}. '
                f"Exactly translatable crons: {sorted(CRON_SHORTHAND)}")
        return dict(CRON_SHORTHAND[key])

    unknown = sorted(set(declared) - set(SCHEDULE_FIELDS))
    if unknown:
        raise ValueError(
            f"schedule has unknown field(s) {unknown}; "
            f"Boomi accepts {list(SCHEDULE_FIELDS)}")
    # Absent fields mean "every", which is what the UI shows as *.
    return dict(_EVERY, **{k: str(v) for k, v in declared.items()})

"""Tests for the Profile, Map and Process DAG generators."""

from __future__ import annotations

import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from boomictl import maps as M          # noqa: E402
from boomictl import process as PR      # noqa: E402
from boomictl import profiles as PF     # noqa: E402
from boomictl.schema import ShapeType   # noqa: E402


class ProfileTests(unittest.TestCase):
    def test_db_profile_preserves_column_order(self):
        """Boomi maps result columns positionally as well as by name, so a
        reordered profile silently shifts every value one column across."""
        xml = PF.database_profile("PG-Order", [
            {"name": "id", "type": "number"},
            {"name": "customer_id", "type": "character"},
            {"name": "total", "type": "number"},
        ])
        root = ET.fromstring(xml)
        fields = root.findall(".//DatabaseElement")
        self.assertEqual([f.get("name") for f in fields],
                         ["id", "customer_id", "total"])
        # `key` is what a Map wires to, and it must not collide with the keys
        # the containers (DBStatement/DBFields/...) take, so columns start
        # after them rather than at 1.
        self.assertEqual([f.get("key") for f in fields], ["5", "6", "7"])

    def test_db_profile_keys_every_node(self):
        """The Atom unboxes getKey() with no null check, so a container
        missing its key is an NPE at process startup, not a 400."""
        xml = PF.database_profile("P", [{"name": "id", "type": "number"}])
        root = ET.fromstring(xml)
        for tag in ("DBStatement", "DBFields", "DBParameters", "DBConditions"):
            node = root.find(".//" + tag)
            self.assertIsNotNone(node, tag)
            self.assertIsNotNone(node.get("key"), f"{tag} needs a key")

    def test_db_profile_rejects_boolean(self):
        """Database profiles have no boolean type; JSON profiles do. A column
        declared boolean is downgraded rather than sent and 400'd."""
        xml = PF.database_profile("P", [{"name": "is_deleted",
                                         "type": "boolean"}])
        root = ET.fromstring(xml)
        field = root.find(".//DatabaseElement")
        self.assertEqual(field.get("dataType"), "character")

    def test_db_profile_emits_the_required_empty_siblings(self):
        """DBFields/DBParameters/DBConditions/sql is a sequence, not a choice:
        all four must be present even when three are empty."""
        xml = PF.database_profile("P", [{"name": "id", "type": "number"}])
        stmt = ET.fromstring(xml).find(".//DBStatement")
        self.assertEqual([c.tag for c in stmt],
                         ["DBFields", "DBParameters", "DBConditions", "sql"])

    def test_json_profile_nests_objects(self):
        xml = PF.json_profile("CB-Order", {
            "key": "character",
            "value": {"id": "number", "_meta": {"lsn": "number"}},
        })
        root = ET.fromstring(xml)
        names = [e.get("name") for e in root.iter("JSONObjectEntry")]
        self.assertIn("_meta", names)
        self.assertIn("lsn", names)

    def test_json_profile_distinguishes_arrays(self):
        """Boomi profiles are strict: an object-typed element rejects an array
        at runtime, so this distinction has to survive generation."""
        xml = PF.json_profile("P", {"tags": ["character"]})
        root = ET.fromstring(xml)
        tags = [e for e in root.iter("JSONObjectEntry")
                if e.get("name") == "tags"][0]
        self.assertIsNotNone(tags.find("JSONArray"))
        self.assertIsNotNone(tags.find("JSONArray/JSONArrayElement"))

    def test_json_profile_keys_match_the_emitted_xml(self):
        """A Map addresses elements by integer key, so json_profile_keys()
        and json_profile() have to agree or every wire lands one field off."""
        fields = {"key": "character", "value": {"id": "number"}}
        root = ET.fromstring(PF.json_profile("P", fields))
        emitted = {e.get("name"): e.get("key")
                   for e in root.iter("JSONObjectEntry")}
        for path, key in PF.json_profile_keys(fields).items():
            self.assertEqual(emitted[path.split("/")[-1]], str(key))

    def test_json_paths_enumerates_leaves(self):
        paths = PF.json_paths({
            "key": "character",
            "value": {"id": "number", "_meta": {"lsn": "number"}},
        })
        self.assertEqual(sorted(paths),
                         ["key", "value/_meta/lsn", "value/id"])


class MapTests(unittest.TestCase):
    def _map(self, **kw):
        defaults = dict(
            name="M", source_profile_id="src", source_profile_type="profile.db",
            dest_profile_id="dst", dest_profile_type="profile.json",
            mappings=[], functions=[],
            source_keys={"id": 1, "a": 2, "b": 3},
            dest_keys={"key": 2, "value/id": 3, "value/_meta/src": 4})
        defaults.update(kw)
        return M.transformation_map(**defaults)

    def test_direct_function_and_default_mappings(self):
        xml = self._map(
            functions=[M.FunctionStep("k", "StringConcat",
                                      [{"value": "order::"}, {"from": "id"}])],
            mappings=[
                M.Mapping(to="key", from_function="k"),
                M.Mapping(to="value/id", from_path="id"),
                M.Mapping(to="value/_meta/src", default="postgres"),
            ])
        root = ET.fromstring(xml)
        # Boomi wires by integer key, not by path.
        by_target = {m.get("toKey"): m for m in root.iter("Mapping")
                     if m.get("toType") == "profile"}
        self.assertEqual(by_target["2"].get("fromType"), "function")
        self.assertEqual(by_target["3"].get("fromType"), "profile")
        self.assertEqual(by_target["3"].get("fromKey"), "1")

        # A constant is not a Mapping at all -- it is a Default.
        default = root.find(".//Defaults/Default")
        self.assertEqual(default.get("toKey"), "4")
        self.assertEqual(default.get("value"), "postgres")

        # ...and the function's own input is wired in as profile -> function.
        into_fn = [m for m in root.iter("Mapping")
                   if m.get("toType") == "function"]
        self.assertEqual(len(into_fn), 1)
        self.assertEqual(into_fn[0].get("fromKey"), "1")

    def test_mapping_needs_exactly_one_source(self):
        with self.assertRaises(M.MapError):
            self._map(mappings=[M.Mapping(to="key")])
        with self.assertRaises(M.MapError):
            self._map(mappings=[M.Mapping(to="key", from_path="id",
                                          default="x")])

    def test_unknown_function_reference_rejected(self):
        with self.assertRaises(M.MapError) as ctx:
            self._map(mappings=[M.Mapping(to="key", from_function="ghost")])
        self.assertIn("ghost", str(ctx.exception))

    def test_duplicate_destination_rejected(self):
        """Last-write-wins in Boomi, so this would be a silent bug."""
        with self.assertRaises(M.MapError) as ctx:
            self._map(mappings=[
                M.Mapping(to="key", from_path="a"),
                M.Mapping(to="key", from_path="b")])
        self.assertIn("more than once", str(ctx.exception))

    def test_destination_path_validated_against_profile(self):
        """A typo'd target would otherwise save fine and drop the field."""
        valid = PF.json_paths({"key": "character",
                               "value": {"id": "number"}})
        with self.assertRaises(M.MapError) as ctx:
            self._map(mappings=[M.Mapping(to="value/typo", from_path="id")],
                      valid_dest_paths=valid)
        self.assertIn("value/typo", str(ctx.exception))

    def test_function_without_inputs_rejected(self):
        with self.assertRaises(M.MapError):
            self._map(functions=[M.FunctionStep("k", "StringConcat", [])])


class ProcessGraphTests(unittest.TestCase):
    def _nodes(self):
        return [
            {"id": "start", "type": ShapeType.START},
            {"id": "work", "type": ShapeType.CONNECTOR},
            {"id": "stop", "type": ShapeType.STOP},
        ]

    def test_linear_graph_builds(self):
        xml = PR.build_process("P", self._nodes(),
                               [["start", "work"], ["work", "stop"]])
        root = ET.fromstring(xml)
        # Boomi's own names, in topological order, with the manifest's ids
        # preserved as labels.
        self.assertEqual([s.get("name") for s in root.iter("shape")],
                         ["shape1", "shape2", "shape3"])
        self.assertEqual([s.get("userlabel") for s in root.iter("shape")],
                         ["start", "work", "stop"])

    def test_cycle_is_rejected(self):
        """A cycle is not a loop in Boomi; it is a process that will not run."""
        nodes = self._nodes() + [{"id": "back", "type": ShapeType.CONNECTOR}]
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", nodes, [
                ["start", "work"], ["work", "back"], ["back", "work"],
                ["work", "stop"]])
        self.assertIn("cycle", str(ctx.exception).lower())

    def test_unreachable_shape_is_rejected(self):
        nodes = self._nodes() + [{"id": "orphan", "type": ShapeType.STOP}]
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", nodes, [["start", "work"], ["work", "stop"]])
        self.assertIn("orphan", str(ctx.exception))

    def test_non_terminal_dead_end_is_rejected(self):
        """Documents reaching a dead end vanish with no diagnostic."""
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "work", "type": ShapeType.CONNECTOR},
        ]
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", nodes, [["start", "work"]])
        self.assertIn("work", str(ctx.exception))

    def test_exactly_one_start_required(self):
        nodes = self._nodes() + [{"id": "start2", "type": ShapeType.START}]
        with self.assertRaises(PR.ProcessGraphError):
            PR.build_process("P", nodes, [
                ["start", "work"], ["start2", "work"], ["work", "stop"]])

    def test_decision_needs_true_and_false_edges(self):
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "d", "type": ShapeType.DECISION},
            {"id": "a", "type": ShapeType.STOP},
            {"id": "b", "type": ShapeType.STOP},
        ]
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", nodes, [
                ["start", "d"], ["d", "a"], ["d", "b"]])
        self.assertIn("true", str(ctx.exception))

        # Boomi selects a branch by <dragpoint identifier=>, so an edge list
        # written false-first must still label each path correctly. The
        # true-first ORDER is cosmetic (it decides which track is drawn on top),
        # but the identifier is load-bearing.
        xml = PR.build_process("P", nodes, [
            ["start", "d"], ["d", "b", "false"], ["d", "a", "true"]])
        root = ET.fromstring(xml)
        label = {sh.get("name"): sh.get("userlabel") for sh in root.iter("shape")}
        decision = [sh for sh in root.iter("shape")
                    if sh.get("userlabel") == "d"][0]
        targets = [label[dp.get("toShape")]
                   for dp in decision.find("dragpoints")]
        self.assertEqual(targets, ["a", "b"])

        by_target = {label[dp.get("toShape")]: dp.get("identifier")
                     for dp in decision.find("dragpoints")}
        self.assertEqual(by_target, {"a": "true", "b": "false"})

    def test_start_shape_is_named_shape1(self):
        """The Atom looks up a listener's operation at the literal key
        "shape1.operation"; any other name and the listener silently
        refuses to start."""
        nodes = [{"id": "kick_off", "type": ShapeType.START},
                 {"id": "done", "type": ShapeType.STOP}]
        root = ET.fromstring(
            PR.build_process("P", nodes, [["kick_off", "done"]]))
        start = [sh for sh in root.iter("shape")
                 if sh.get("shapetype") == "start"][0]
        self.assertEqual(start.get("name"), "shape1")
        self.assertEqual(start.get("userlabel"), "kick_off")

    def test_trycatch_needs_try_and_catch_edges(self):
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "tc", "type": ShapeType.TRY_CATCH},
            {"id": "ok", "type": ShapeType.STOP},
            {"id": "err", "type": ShapeType.STOP},
        ]
        with self.assertRaises(PR.ProcessGraphError):
            PR.build_process("P", nodes, [
                ["start", "tc"], ["tc", "ok"], ["tc", "err"]])

    def test_trycatch_dragpoints_carry_boomi_branch_identifiers(self):
        """try -> "default", catch -> "error".

        CatchErrorsShape.NEXT_LIST is ["default", "error"] and the runtime
        resolves branches through DragPoint.getIdentifier(). With no identifier
        the shape runs NEITHER branch and still reports success, so this is the
        difference between a working process and one that is green and inert.
        """
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "tc", "type": ShapeType.TRY_CATCH},
            {"id": "ok", "type": ShapeType.STOP},
            {"id": "err", "type": ShapeType.STOP},
        ]
        root = ET.fromstring(PR.build_process("P", nodes, [
            ["start", "tc"], ["tc", "ok", "try"], ["tc", "err", "catch"]]))
        label = {sh.get("name"): sh.get("userlabel") for sh in root.iter("shape")}
        tc = [sh for sh in root.iter("shape")
              if sh.get("userlabel") == "tc"][0]
        by_target = {label[dp.get("toShape")]: dp.get("identifier")
                     for dp in tc.find("dragpoints")}
        self.assertEqual(by_target, {"ok": "default", "err": "error"})

    def test_unbranched_shapes_have_no_identifier(self):
        """Only branching shapes key their next shape by name."""
        nodes = [{"id": "start", "type": ShapeType.START},
                 {"id": "done", "type": ShapeType.STOP}]
        root = ET.fromstring(PR.build_process("P", nodes, [["start", "done"]]))
        for dp in root.iter("dragpoint"):
            self.assertIsNone(dp.get("identifier"))

    def test_duplicate_node_ids_rejected(self):
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "x", "type": ShapeType.CONNECTOR},
            {"id": "x", "type": ShapeType.STOP},
        ]
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", nodes, [["start", "x"]])
        self.assertIn("duplicate", str(ctx.exception).lower())

    def test_edge_to_unknown_node_rejected(self):
        with self.assertRaises(PR.ProcessGraphError) as ctx:
            PR.build_process("P", self._nodes(),
                             [["start", "work"], ["work", "nowhere"]])
        self.assertIn("nowhere", str(ctx.exception))

    def test_layout_advances_left_to_right(self):
        xml = PR.build_process("P", self._nodes(),
                               [["start", "work"], ["work", "stop"]])
        root = ET.fromstring(xml)
        xs = [int(s.get("x")) for s in root.iter("shape")]
        self.assertEqual(xs, sorted(xs))
        self.assertEqual(len(set(xs)), 3, "each level needs a distinct x")

    def test_parallel_branches_get_distinct_y(self):
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "d", "type": ShapeType.DECISION},
            {"id": "a", "type": ShapeType.STOP},
            {"id": "b", "type": ShapeType.STOP},
        ]
        xml = PR.build_process("P", nodes, [
            ["start", "d"], ["d", "a", "true"], ["d", "b", "false"]])
        root = ET.fromstring(xml)
        coords = {s.get("userlabel"): (int(s.get("x")), int(s.get("y")))
                  for s in root.iter("shape")}
        self.assertEqual(coords["a"][0], coords["b"][0])
        self.assertNotEqual(coords["a"][1], coords["b"][1])

    def test_scripts_land_in_cdata_unescaped(self):
        groovy = 'for (int i = 0; i < n; i++) { x = "order::${row.id}" }'
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "dp", "type": ShapeType.DATA_PROCESS,
             "config": {"scripts": [{"language": "groovy", "source": groovy}]}},
            {"id": "stop", "type": ShapeType.STOP},
        ]
        xml = PR.finalize_cdata(
            PR.build_process("P", nodes, [["start", "dp"], ["dp", "stop"]]))

        self.assertIn("<![CDATA[", xml)
        body = xml.split("<![CDATA[")[1].split("]]>")[0]
        self.assertIn("i < n", body, "operators must not be XML-escaped")
        self.assertIn("${row.id}", body, "Groovy GString must survive intact")
        self.assertNotIn("&lt;", body)

    def test_cdata_terminator_in_script_is_split(self):
        """A literal ]]> would close the section early and break the XML."""
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "dp", "type": ShapeType.DATA_PROCESS,
             "config": {"scripts": [{"source": "def x = a[b[c]]>d"}]}},
            {"id": "stop", "type": ShapeType.STOP},
        ]
        xml = PR.finalize_cdata(
            PR.build_process("P", nodes, [["start", "dp"], ["dp", "stop"]]))
        ET.fromstring(xml)   # must still parse


if __name__ == "__main__":
    unittest.main(verbosity=2)


class ComponentIdStampingTests(unittest.TestCase):
    """Regression: the first live 400.

        400  URL ID <guid> does not match Component ID null

    Boomi requires POST /Component/{id} to carry componentId in the BODY too.
    """

    def test_stamps_component_id_on_root(self):
        from boomictl import components as C
        xml = C.connection("A", "http", {"url": "u"})
        out = C.with_component_id(xml, "abc-123")
        self.assertIn('componentId="abc-123"', out)
        self.assertEqual(ET.fromstring(out).attrib["componentId"], "abc-123")

    def test_replaces_an_existing_component_id(self):
        from boomictl import components as C
        xml = C.connection("A", "http", {"url": "u"}, component_id="old-id")
        out = C.with_component_id(xml, "new-id")
        self.assertNotIn("old-id", out)
        self.assertEqual(out.count("componentId="), 1)

    def test_preserves_cdata(self):
        """A regex is used instead of an ElementTree round-trip precisely
        because re-serializing would escape every < and & inside the Groovy."""
        from boomictl import components as C

        groovy = 'for (i = 0; i < n; i++) { k = "order::${row.id}" }'
        nodes = [
            {"id": "start", "type": ShapeType.START},
            {"id": "dp", "type": ShapeType.DATA_PROCESS,
             "config": {"scripts": [{"source": groovy}]}},
            {"id": "stop", "type": ShapeType.STOP},
        ]
        xml = PR.finalize_cdata(
            PR.build_process("P", nodes, [["start", "dp"], ["dp", "stop"]]))
        out = C.with_component_id(xml, "abc-123")

        self.assertIn('componentId="abc-123"', out)
        body = out.split("<![CDATA[")[1].split("]]>")[0]
        self.assertIn("i < n", body)
        self.assertIn("${row.id}", body)
        self.assertNotIn("&lt;", body)
        ET.fromstring(out)

    def test_self_closing_root_is_handled(self):
        from boomictl import components as C
        xml = ('<?xml version="1.0"?>\n<bns:Component '
               'xmlns:bns="http://api.platform.boomi.com/" '
               'type="process" name="P"/>')
        out = C.with_component_id(xml, "abc-123")
        self.assertEqual(ET.fromstring(out).attrib["componentId"], "abc-123")


class ConfirmedConnectionSchemaTests(unittest.TestCase):
    """Schema confirmed against a live account on 2026-08-25.

    The first live 400 was:
        cvc-complex-type.2.4.d: Invalid content was found starting with
        element 'class'. No child element is expected at this point.

    Export revealed the real shape: a <GenericConnectionConfig> wrapper
    containing uniform <field id/type/value> elements.
    """

    def test_fields_are_field_elements_in_a_wrapper(self):
        from boomictl import components as C
        xml = C.connection("PG-Shop", "officialboomi-X3979C-dbv2da-prod",
                           {"url": "jdbc:postgresql://h/db", "username": "u"})
        root = ET.fromstring(xml)

        cfg = root.find(".//GenericConnectionConfig")
        self.assertIsNotNone(cfg, "wrapper element is required")

        fields = {f.get("id"): f for f in cfg.findall("field")}
        self.assertEqual(set(fields), {"url", "username"})
        self.assertEqual(fields["url"].get("value"), "jdbc:postgresql://h/db")
        self.assertEqual(fields["url"].get("type"), "string")

        # The old flat form must be gone.
        self.assertIsNone(root.find(".//url"))

    def test_password_fields_get_password_type(self):
        from boomictl import components as C
        xml = C.connection("C", "sub", {"password": "s3cret",
                                        "api_token": "t", "url": "u"})
        fields = {f.get("id"): f.get("type")
                  for f in ET.fromstring(xml).findall(".//field")}
        self.assertEqual(fields["password"], "password")
        self.assertEqual(fields["api_token"], "password")
        self.assertEqual(fields["url"], "string")

    def test_explicit_field_list_overrides_inference(self):
        """Inference is conservative; the explicit form is the escape hatch
        when a connector expects a type we would guess wrong."""
        from boomictl import components as C
        xml = C.connection("C", "sub", [
            {"id": "port", "type": "integer", "value": "5432"},
            {"id": "useSSL", "type": "boolean", "value": "true"},
        ])
        fields = {f.get("id"): (f.get("type"), f.get("value"))
                  for f in ET.fromstring(xml).findall(".//field")}
        self.assertEqual(fields["port"], ("integer", "5432"))
        self.assertEqual(fields["useSSL"], ("boolean", "true"))

    def test_bool_and_int_inference(self):
        from boomictl import components as C
        xml = C.connection("C", "sub", {"useSSL": True, "poolSize": 10})
        fields = {f.get("id"): (f.get("type"), f.get("value"))
                  for f in ET.fromstring(xml).findall(".//field")}
        self.assertEqual(fields["useSSL"], ("boolean", "true"))
        self.assertEqual(fields["poolSize"], ("integer", "10"))

    def test_operation_uses_the_same_field_layout(self):
        from boomictl import components as C
        xml = C.operation("Op", "sub", "GET", {"statement": "SELECT 1"})
        root = ET.fromstring(xml)
        # <Operation>, not <GenericConnectorAction>. And the fields live two
        # levels down, inside Configuration/GenericOperationConfig -- the
        # Component API accepts ANY shape here and only fails at runtime, so
        # this is asserted against Boomi's own operation.xsd, not against a
        # 400. See operation() for where that schema came from.
        self.assertIsNone(root.find(".//GenericConnectorAction"))
        op = root.find(".//Operation")
        self.assertIsNotNone(op)
        self.assertEqual([c.tag for c in op],
                         ["Archiving", "Configuration", "Processing",
                          "Tracking", "Caching"])

        cfg = op.find("Configuration/GenericOperationConfig")
        # The Database connector's GET is EXECUTE + a custom discriminator.
        self.assertEqual(cfg.get("operationType"), "EXECUTE")
        self.assertEqual(cfg.get("customOperationType"), "GET")
        self.assertEqual(cfg.find("field").get("id"), "statement")


class ScheduleVocabularyTests(unittest.TestCase):
    """A declared schedule must become a real one, or fail loudly.

    Boomi keeps process schedules on the process+runtime pairing, not in the
    process component, so a manifest that says "run every minute" used to be
    decoration: the component deployed happily and the process never ran. There
    is no error anywhere -- ProcessSchedules even returns a record, created at
    deployment with an EMPTY Schedule list, so the API looks configured too.
    """

    def test_translatable_cron_becomes_boomi_fields(self):
        from boomictl.schema import schedule_entry, SCHEDULE_FIELDS
        every_minute = schedule_entry("0 * * * * ?")
        self.assertEqual(set(every_minute), set(SCHEDULE_FIELDS))
        self.assertTrue(all(v == "*" for v in every_minute.values()))
        self.assertEqual(schedule_entry("*/15 * * * *")["minutes"], "0/15")

    def test_untranslatable_cron_is_refused_not_approximated(self):
        """Boomi has no seconds field and no `?`, so most crons cannot be
        expressed exactly. A schedule that is nearly right is worse than one
        that is refused -- nothing downstream ever reports firing at the wrong
        time."""
        from boomictl.schema import schedule_entry
        with self.assertRaises(ValueError) as ctx:
            schedule_entry("30 7 * * 1-5 ?")
        self.assertIn("no exact Boomi equivalent", str(ctx.exception))

    def test_explicit_fields_pass_through_and_default_to_every(self):
        from boomictl.schema import schedule_entry
        entry = schedule_entry({"minutes": "0/5", "hours": "9"})
        self.assertEqual(entry["minutes"], "0/5")
        self.assertEqual(entry["hours"], "9")
        self.assertEqual(entry["daysOfWeek"], "*")

    def test_unknown_schedule_field_is_rejected(self):
        from boomictl.schema import schedule_entry
        with self.assertRaises(ValueError) as ctx:
            schedule_entry({"seconds": "0"})
        self.assertIn("seconds", str(ctx.exception))

    def test_start_shape_does_not_carry_the_schedule(self):
        """It belongs on the deployment; the shape really is <noaction/>."""
        nodes = [{"id": "start", "type": ShapeType.START,
                  "config": {"startType": "schedule", "cron": "0 * * * * ?"}},
                 {"id": "done", "type": ShapeType.STOP}]
        root = ET.fromstring(PR.build_process("P", nodes, [["start", "done"]]))
        start = [sh for sh in root.iter("shape")
                 if sh.get("shapetype") == "start"][0]
        noaction = start.find("configuration/noaction")
        self.assertIsNotNone(noaction)
        self.assertEqual(noaction.attrib, {})

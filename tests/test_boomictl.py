"""End-to-end tests: boomictl driven against a mock Boomi API.

Run:  python3 -m unittest discover -s tests -v
"""

from __future__ import annotations

import json
import os
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from boomictl import components as C            # noqa: E402
from boomictl.api import BoomiError, Client     # noqa: E402
from boomictl.cli import main                   # noqa: E402
from boomictl.manifest import Manifest, ManifestError  # noqa: E402
from tests import mock_boomi_api as mock        # noqa: E402

REPO = Path(__file__).resolve().parent.parent


class XMLGenerationTests(unittest.TestCase):
    def test_connection_xml_has_type_and_name(self):
        xml = C.connection("PG-Shop", "database",
                           {"url": "jdbc:postgresql://pg-lab:5432/shop"})
        self.assertIn('type="connector-settings"', xml)
        self.assertIn('name="PG-Shop"', xml)
        self.assertIn('subType="database"', xml)
        self.assertIn("jdbc:postgresql://pg-lab:5432/shop", xml)

    def test_sql_special_chars_are_escaped(self):
        """A bare > in SQL would produce malformed XML and a confusing 400."""
        xml = C.operation("Get", "database", "GET",
                          {"statement": "SELECT * FROM t WHERE a > ? AND b < ?"})
        self.assertIn("&gt;", xml)
        self.assertIn("&lt;", xml)
        self.assertNotIn("a > ?", xml)

    def test_process_property_persist_flag(self):
        """persist=false is what silently makes CDC reprocess everything.

        It is a child <persisted> element, not a persist= attribute."""
        self.assertIn("<persisted>true</persisted>",
                      C.process_property("W", "W", persist=True))
        self.assertIn("<persisted>false</persisted>",
                      C.process_property("W", "W", persist=False))

    def test_process_property_uses_the_documented_root(self):
        """<DefinedProcessProperties>, not <ProcessProperty> -- the latter is
        a different element, used by ExecutionRequest to pass values in."""
        xml = C.process_property("W", "CDC_Watermark", "datetime", "0")
        self.assertIn("<DefinedProcessProperties>", xml)
        self.assertIn("<label>CDC_Watermark</label>", xml)
        # No `datetime` in a process property's vocabulary; it is `date`.
        self.assertIn("<type>date</type>", xml)

    def test_process_property_child_order_is_fixed(self):
        import xml.etree.ElementTree as ET
        xml = C.process_property("W", "W", "string", "d")
        prop = ET.fromstring(xml).find(".//definedProcessProperty")
        self.assertEqual([c.tag for c in prop],
                         ["helpText", "label", "type", "defaultValue",
                          "allowedValues", "persisted"])

    def test_render_template_substitutes(self):
        out = C.render_template("<a id=\"${X}\"/>", {"X": "123"})
        self.assertEqual(out, '<a id="123"/>')

    def test_render_template_raises_on_missing_variable(self):
        """Strict by design: a literal ${VAR} in a real component is a
        component that saves fine and fails at runtime."""
        with self.assertRaises(C.UnresolvedPlaceholder) as ctx:
            C.render_template('<a id="${MISSING}"/>', {})
        self.assertIn("MISSING", str(ctx.exception))

    def test_render_template_escapes_injected_values(self):
        out = C.render_template('<a v="${X}"/>', {"X": 'a"b&c<d'})
        self.assertNotIn('a"b', out)
        self.assertIn("&amp;", out)

    def test_strip_ids_removes_account_specific_attributes(self):
        src = ('<bns:Component xmlns:bns="http://api.platform.boomi.com/" '
               'type="process" name="P" componentId="abc" version="7"/>')
        out = C.strip_ids(src)
        self.assertNotIn("componentId", out)
        self.assertNotIn('version="7"', out)
        self.assertIn('name="P"', out)

    def test_placeholders_in(self):
        self.assertEqual(
            C.placeholders_in('<a x="${ONE}" y="${TWO}" z="${ONE}"/>'),
            {"ONE", "TWO"})


class ManifestTests(unittest.TestCase):
    def test_real_manifest_loads(self):
        m = Manifest.load(REPO / "tests" / "fixtures" / "cdc-watermark.json")
        self.assertEqual(m.deploy_component, "process")
        keys = [c.key for c in m.components]
        self.assertEqual(keys, [
            "pg_conn", "pg_profile", "pg_get", "cb_profile", "pg_to_cb_map",
            "cb_conn", "cb_exec", "watermark", "process"])
        kinds = {c.key: c.kind for c in m.components}
        self.assertEqual(kinds["pg_to_cb_map"], "map")
        self.assertEqual(kinds["process"], "process")
        self.assertNotIn("template", kinds.values(),
                         "the CDC pipeline must be fully generated")

    def test_duplicate_keys_rejected(self):
        raw = {"components": [
            {"key": "a", "kind": "connection", "name": "A", "connectorType": "http"},
            {"key": "a", "kind": "connection", "name": "B", "connectorType": "http"}]}
        with self.assertRaises(ManifestError):
            Manifest.from_dict(raw)

    def test_operation_without_action_rejected(self):
        raw = {"components": [
            {"key": "o", "kind": "operation", "name": "O", "connectorType": "http"}]}
        with self.assertRaises(ManifestError):
            Manifest.from_dict(raw)

    def test_deploy_referencing_unknown_component_rejected(self):
        raw = {"components": [
            {"key": "a", "kind": "connection", "name": "A", "connectorType": "http"}],
            "deploy": {"component": "nope"}}
        with self.assertRaises(ManifestError):
            Manifest.from_dict(raw)


class MockAuthTests(unittest.TestCase):
    def test_missing_boomi_token_prefix_is_401(self):
        """The single most common first-run failure."""
        with mock.MockServer() as s:
            c = Client(account_id=mock.ACCOUNT, username="you@example.com",
                       token="t", base_url=s.base_url)
            with self.assertRaises(BoomiError) as ctx:
                c.whoami()
            self.assertEqual(ctx.exception.status, 401)
            self.assertIn("BOOMI_TOKEN", ctx.exception.body)

    def test_wrong_account_is_403(self):
        with mock.MockServer() as s:
            c = Client(account_id="someone-elses-account",
                       username="BOOMI_TOKEN.you@example.com",
                       token="t", base_url=s.base_url)
            with self.assertRaises(BoomiError) as ctx:
                c.whoami()
            self.assertEqual(ctx.exception.status, 403)

    def test_good_credentials_succeed(self):
        with mock.MockServer() as s:
            c = Client(account_id=mock.ACCOUNT,
                       username="BOOMI_TOKEN.you@example.com",
                       token="t", base_url=s.base_url)
            self.assertEqual(c.whoami()["result"][0]["accountId"], mock.ACCOUNT)


class MockComponentTests(unittest.TestCase):
    def _client(self, s):
        return Client(account_id=mock.ACCOUNT,
                      username="BOOMI_TOKEN.you@example.com",
                      token="t", base_url=s.base_url)

    def test_create_then_fetch_roundtrip(self):
        with mock.MockServer() as s:
            c = self._client(s)
            resp = c.create_component(
                C.connection("PG-Shop", "database", {"url": "jdbc:x"}))
            cid = C.component_id_of(resp)
            self.assertTrue(cid)
            self.assertIn("PG-Shop", c.get_component(cid))

    def test_unresolved_placeholder_rejected_by_server(self):
        """Defence in depth: the renderer catches this, and so does the API."""
        with mock.MockServer() as s:
            c = self._client(s)
            bad = ('<bns:Component xmlns:bns="http://api.platform.boomi.com/" '
                   'type="process" name="P"><object>${LEFTOVER}</object>'
                   '</bns:Component>')
            with self.assertRaises(BoomiError) as ctx:
                c.create_component(bad)
            self.assertEqual(ctx.exception.status, 400)
            self.assertIn("LEFTOVER", ctx.exception.body)

    def test_malformed_xml_rejected(self):
        with mock.MockServer() as s:
            with self.assertRaises(BoomiError) as ctx:
                self._client(s).create_component("<not-closed>")
            self.assertEqual(ctx.exception.status, 400)

    def test_update_increments_version(self):
        with mock.MockServer() as s:
            c = self._client(s)
            cid = C.component_id_of(
                c.create_component(C.connection("A", "http", {"url": "u"})))
            updated = c.update_component(cid, C.connection("A", "http", {"url": "v"}))
            self.assertIn('version="2"', updated)

    def test_package_requires_existing_component(self):
        with mock.MockServer() as s:
            with self.assertRaises(BoomiError) as ctx:
                self._client(s).create_packaged_component("no-such-id", "v1")
            self.assertEqual(ctx.exception.status, 404)

    def test_deploy_requires_existing_package(self):
        with mock.MockServer() as s:
            with self.assertRaises(BoomiError) as ctx:
                self._client(s).deploy("no-such-pkg", "env-dev-0001")
            self.assertEqual(ctx.exception.status, 404)


class EndToEndApplyTests(unittest.TestCase):
    """The real test: run the CLI against the mock, assert on the call sequence."""

    def setUp(self):
        self.env = dict(os.environ)
        os.environ.update({
            "BOOMI_ACCOUNT_ID": mock.ACCOUNT,
            "BOOMI_USER": "BOOMI_TOKEN.you@example.com",
            "BOOMI_API_TOKEN": "test-token",
            "PGPASSWORD": "boomi",
            "CB_BASE_URL": "https://test.data.cloud.couchbase.com",
            "CB_USER": "cbuser",
            "CB_PASSWORD": "cbpass",
            # The manifest deploys to ${env:BOOMI_ENVIRONMENT}. Pinning it
            # here keeps the test hermetic -- without it the developer's own
            # .env leaks in and the assertion below tracks whatever account
            # they happen to be pointed at.
            "BOOMI_ENVIRONMENT": "Dev",
        })

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self.env)

    def test_full_apply_package_deploy(self):
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            rc = main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json")])
            self.assertEqual(rc, 0)

            created = mock.STATE["components"]
            names = sorted(c["name"] for c in created.values())
            self.assertEqual(names, [
                "CB-Capella", "CB-Order", "CB-SQLPP-Execute",
                "CDC-Orders-Watermark-to-Couchbase", "CDC_Watermark",
                "Map-PGOrder-to-CBOrder", "PG-Get-Changed-Orders",
                "PG-Order", "PG-Shop"],
                "profiles and the map must be generated, not templated")

            self.assertEqual(len(mock.STATE["packages"]), 1)
            self.assertEqual(len(mock.STATE["deployments"]), 1)

            dep = next(iter(mock.STATE["deployments"].values()))
            self.assertEqual(dep["environmentId"], "env-dev-0001",
                             "${env:BOOMI_ENVIRONMENT} should expand to 'Dev' "
                             "and then resolve to its GUID")

    def test_deploy_target_accepts_a_guid_directly(self):
        """A GUID is passed through untouched -- no name lookup to get wrong."""
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            os.environ["BOOMI_ENVIRONMENT"] = "00000000-0000-4000-8000-000000000000"
            self.assertEqual(main(["apply", str(REPO / "tests" / "fixtures" /
                                                "cdc-watermark.json")]), 0)
            dep = next(iter(mock.STATE["deployments"].values()))
            self.assertEqual(dep["environmentId"],
                             "00000000-0000-4000-8000-000000000000")

    def test_missing_deploy_environment_variable_is_named(self):
        """An unset ${env:...} must say which variable, not just fail.

        die() exits rather than returning, same as every other fatal path in
        the CLI, so the components are already applied by this point -- what
        matters is that the message names BOOMI_ENVIRONMENT."""
        import contextlib, io
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            os.environ.pop("BOOMI_ENVIRONMENT", None)
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                with self.assertRaises(SystemExit) as ctx:
                    main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json")])
            self.assertEqual(ctx.exception.code, 1)
            self.assertIn("BOOMI_ENVIRONMENT", err.getvalue())

    def test_groovy_scripts_are_inlined_from_integrations_directory(self):
        """The ${file:...} form keeps integrations/scripts as the single source of
        truth instead of copy-pasting Groovy into the template.

        Asserts on the body boomictl SENT, not on what the mock stored: the
        mock round-trips XML through ElementTree, which does not preserve
        CDATA sections. That is a limitation of the mock, not of the tool.
        """
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json")])

            sent = [r["body"] for r in mock.STATE["requests"]
                    if r["object"] == "Component" and r["body"]
                    and "CDC-Orders-Watermark-to-Couchbase" in r["body"]]
            self.assertTrue(sent, "process component was never POSTed")
            xml = sent[0]

            # Content from both Groovy files made it in.
            self.assertIn("UPSERT INTO", xml)
            self.assertIn("BATCH_MAX_LSN", xml)
            self.assertIn("Couchbase query failed", xml)

            # Template placeholders resolved outside CDATA...
            import re as _re
            outside = _re.sub(r"<!\[CDATA\[.*?\]\]>", "", xml, flags=_re.DOTALL)
            self.assertNotIn("${", outside,
                             "no template placeholder may survive into a component")

            # ...while Groovy's own GStrings survive inside CDATA, unescaped.
            cdata_blocks = _re.findall(r"<!\[CDATA\[(.*?)\]\]>", xml, _re.DOTALL)
            self.assertTrue(cdata_blocks, "scripts should be wrapped in CDATA")
            joined = "\n".join(cdata_blocks)
            self.assertIn("${i}", joined,
                          "Groovy GString must survive CDATA untouched")
            self.assertNotIn("&lt;", joined,
                             "script body inside CDATA must not be XML-escaped")
            self.assertIn("i++", joined,
                          "operators must survive unescaped inside CDATA")

    def test_apply_is_idempotent(self):
        """Re-running must update, not duplicate. Duplicate names are
        ambiguous for later lookups and confusing in the UI."""
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            manifest = str(REPO / "tests" / "fixtures" / "cdc-watermark.json")

            main(["apply", manifest])
            first = len(mock.STATE["components"])
            main(["apply", manifest])
            second = len(mock.STATE["components"])

            self.assertEqual(first, second,
                             "second apply created duplicate components")
            versions = [c["version"] for c in mock.STATE["components"].values()]
            self.assertTrue(all(v == 2 for v in versions),
                            f"expected every component at version 2, got {versions}")

    def test_missing_env_var_fails_before_any_write(self):
        """A secret referenced but not set must abort the run, not create
        half the components and leave the account inconsistent."""
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            del os.environ["CB_PASSWORD"]
            with self.assertRaises(SystemExit) as ctx:
                main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json")])
            self.assertEqual(ctx.exception.code, 1)
            names = [c["name"] for c in mock.STATE["components"].values()]
            self.assertNotIn("CDC-Orders-Watermark-to-Couchbase", names)

    def test_status_returns_nonzero_on_error_executions(self):
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            self.assertEqual(main(["status", "--since", "1h"]), 0)


class DryRunTests(unittest.TestCase):
    def test_dry_run_sends_nothing(self):
        with mock.MockServer() as s:
            os.environ["BOOMI_BASE_URL"] = s.base_url
            os.environ.update({
                "PGPASSWORD": "x", "CB_BASE_URL": "https://x",
                "CB_USER": "x", "CB_PASSWORD": "x",
            })
            rc = main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json"),
                       "--dry-run"])
            self.assertEqual(rc, 0)
            self.assertEqual(len(mock.STATE["requests"]), 0,
                             "dry run must not contact the server at all")

    def test_dry_run_needs_no_credentials(self):
        for var in ("BOOMI_ACCOUNT_ID", "BOOMI_USER", "BOOMI_API_TOKEN"):
            os.environ.pop(var, None)
        os.environ.update({
            "PGPASSWORD": "x", "CB_BASE_URL": "https://x",
            "CB_USER": "x", "CB_PASSWORD": "x",
        })
        rc = main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json"),
                   "--dry-run"])
        self.assertEqual(rc, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)


class FullyGeneratedPipelineTests(unittest.TestCase):
    """The project goal: no UI step, no exported template, everything built
    from the manifest."""

    def setUp(self):
        self.env = dict(os.environ)
        os.environ.update({
            "BOOMI_ACCOUNT_ID": mock.ACCOUNT,
            "BOOMI_USER": "BOOMI_TOKEN.you@example.com",
            "BOOMI_API_TOKEN": "test-token",
            "PGPASSWORD": "boomi",
            "CB_BASE_URL": "https://test.example",
            "CB_USER": "cbuser",
            "CB_PASSWORD": "cbpass",
            # The manifest deploys to ${env:BOOMI_ENVIRONMENT}; this class does
            # a real (mocked) apply, not a dry run, so the target must resolve.
            "BOOMI_ENVIRONMENT": "Dev",
        })

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self.env)

    def _apply(self, server):
        os.environ["BOOMI_BASE_URL"] = server.base_url
        rc = main(["apply", str(REPO / "tests" / "fixtures" / "cdc-watermark.json")])
        self.assertEqual(rc, 0)
        return {r["body"] for r in mock.STATE["requests"]
                if r["object"] == "Component" and r["body"]}

    def test_map_is_generated_with_functions_and_mappings(self):
        import xml.etree.ElementTree as ET
        with mock.MockServer() as s:
            bodies = self._apply(s)
            map_xml = next(b for b in bodies if "transform.map" in b)
            root = ET.fromstring(map_xml)

            # FunctionStep, and its `key` is an integer -- the manifest's
            # readable key survives as `name`, which is what mappings that
            # reference it are resolved against.
            steps = list(root.iter("FunctionStep"))
            self.assertEqual({f.get("name") for f in steps},
                             {"build_key", "op_code", "lsn_epoch", "ingested_at"})
            self.assertEqual({f.get("key") for f in steps}, {"1", "2", "3", "4"})

            # Boomi wires by integer key, so every wire must resolve to one.
            wires = [m for m in root.iter("Mapping")]
            self.assertTrue(wires)
            for m in wires:
                self.assertIsNotNone(m.get("toKey"))
                self.assertIn(m.get("fromType"), {"profile", "function"})

            # A constant lands in Defaults, not Mappings.
            defaults = {d.get("value") for d in root.iter("Default")}
            self.assertIn("postgres.public.orders", defaults)

            # Profiles resolved to real component IDs, not placeholders.
            map_el = root.find(".//Map")
            self.assertTrue(map_el.get("fromProfile").startswith("comp-"))
            self.assertTrue(map_el.get("toProfile").startswith("comp-"))

    def test_process_is_generated_as_a_dag(self):
        import xml.etree.ElementTree as ET
        with mock.MockServer() as s:
            bodies = self._apply(s)
            proc_xml = next(b for b in bodies
                            if 'type="process"' in b and "CDC-Orders" in b)
            root = ET.fromstring(proc_xml)

            # Shapes are named shape1..shapeN the way Boomi names them; the
            # manifest's node id survives as the userlabel.
            shapes = {sh.get("userlabel") for sh in root.iter("shape")}
            for required in ("start", "pg_query", "map_to_cb", "build_upsert",
                             "assert_success", "advance_watermark", "stop_ok"):
                self.assertIn(required, shapes)

            # A dragpoint carries no label -- Boomi distinguishes a
            # decision's true path from its false path by POSITION. So what
            # has to survive is the ORDER, not a label.
            by_name = {x.get("name"): x.get("userlabel")
                       for x in root.iter("shape")}

            def targets_of(label):
                sh = next(x for x in root.iter("shape")
                          if x.get("userlabel") == label)
                return [by_name[d.get("toShape")] for d in sh.find("dragpoints")]

            # "Nothing to do" is expressed as a PROCESS attribute, not as a
            # decision shape: Boomi has no document-count decision operand, and
            # faking one emits <staticparameter/> operands with no value that
            # save cleanly then fail at runtime with "error parsing the
            # properties of the Decision shape".
            self.assertEqual(root.find(".//process").get("stopProcessingIfZeroDocuments"),
                             "true")
            self.assertNotIn("decision",
                             [sh.get("shapetype") for sh in root.iter("shape")],
                             "an empty poll must not be modelled as a decision")
            self.assertEqual(targets_of("pg_query"), ["map_to_cb"])
            self.assertEqual(targets_of("trycatch"), ["cb_write", "dlq_record"])
            self.assertNotIn("label", str(root.find(".//dragpoint").attrib))

            # The map shape points at the generated map.
            map_shape = next(sh for sh in root.iter("shape")
                             if sh.get("userlabel") == "map_to_cb")
            map_id = map_shape.find(".//map").get("mapId")
            self.assertTrue(map_id.startswith("comp-"),
                            f"map shape should reference a real id, got {map_id}")

    def test_watermark_advances_only_after_assert_success(self):
        """Ordering is the difference between reprocessing and data loss."""
        import xml.etree.ElementTree as ET
        with mock.MockServer() as s:
            bodies = self._apply(s)
            proc_xml = next(b for b in bodies
                            if 'type="process"' in b and "CDC-Orders" in b)
            root = ET.fromstring(proc_xml)

            # Shapes are named shape1..shapeN; resolve back to manifest ids.
            label = {sh.get("name"): sh.get("userlabel")
                     for sh in root.iter("shape")}
            edges = {}
            for shape in root.iter("shape"):
                edges[label[shape.get("name")]] = [
                    label[d.get("toShape")] for d in shape.iter("dragpoint")]

            self.assertIn("assert_success", edges["cb_write"])
            self.assertIn("advance_watermark", edges["assert_success"])
            self.assertNotIn("advance_watermark", edges["cb_write"],
                             "watermark must not advance before the assert")

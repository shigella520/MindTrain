import importlib.util
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

import yaml


ROOT = Path(__file__).resolve().parents[1]
BRIDGE_PATH = ROOT / "plugins/mindtrain/scripts/mindtrain_mcp_bridge.py"
SPEC = importlib.util.spec_from_file_location("mindtrain_mcp_bridge", BRIDGE_PATH)
BRIDGE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BRIDGE)
CONFIGURE = "configure_mindtrain_instance"


class MindTrainPluginTest(unittest.TestCase):
    def test_release_versions_align_and_compatibility_floor_is_valid(self):
        namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
        project_version = ET.parse(ROOT / "pom.xml").getroot().findtext("m:version", namespaces=namespace)
        manifest_version = json.loads(
            (ROOT / "plugins/mindtrain/.codex-plugin/plugin.json").read_text()
        )["version"]
        web_version = json.loads((ROOT / "apps/web/package.json").read_text())["version"]
        openapi_version = yaml.safe_load(
            (ROOT / "contracts/openapi/trainer-core.yaml").read_text()
        )["info"]["version"]
        compatibility_source = (
            ROOT / "apps/trainer-mcp/src/main/java/io/github/shigella520/mindtrain/mcp/McpCompatibility.java"
        ).read_text()

        expected = ".".join(str(part) for part in BRIDGE.normalized_version(manifest_version))
        self.assertEqual(expected, project_version.removesuffix("-SNAPSHOT"))
        self.assertEqual(expected, web_version)
        self.assertEqual(expected, openapi_version)
        minimum_match = re.search(r'MINIMUM_PLUGIN_VERSION = "([^"]+)"', compatibility_source)
        self.assertIsNotNone(minimum_match)
        minimum_version = BRIDGE.normalized_version(minimum_match.group(1))
        self.assertIsNotNone(minimum_version)
        self.assertLessEqual(minimum_version, BRIDGE.normalized_version(expected))

    def test_marketplace_plugin_and_mcp_manifests_are_consistent(self):
        marketplace = json.loads((ROOT / ".agents/plugins/marketplace.json").read_text())
        plugin = json.loads((ROOT / "plugins/mindtrain/.codex-plugin/plugin.json").read_text())
        mcp = json.loads((ROOT / "plugins/mindtrain/.mcp.json").read_text())

        self.assertEqual("mindtrain", marketplace["name"])
        self.assertEqual("mindtrain", marketplace["plugins"][0]["name"])
        self.assertEqual("./plugins/mindtrain", marketplace["plugins"][0]["source"]["path"])
        self.assertEqual("ON_USE", marketplace["plugins"][0]["policy"]["authentication"])
        self.assertEqual("mindtrain", plugin["name"])
        self.assertEqual("./.mcp.json", plugin["mcpServers"])
        self.assertIn("mindtrain", mcp["mcpServers"])
        for field in ("composerIcon", "logo", "logoDark"):
            asset = ROOT / "plugins/mindtrain" / plugin["interface"][field]
            self.assertTrue(asset.is_file(), f"missing plugin asset: {asset}")

    def test_skill_and_starter_prompts_use_the_mindtrain_name(self):
        plugin = json.loads((ROOT / "plugins/mindtrain/.codex-plugin/plugin.json").read_text())
        prompts = plugin["interface"]["defaultPrompt"]

        self.assertTrue(all("$mindtrain" in prompt for prompt in prompts))
        self.assertTrue(all(prompt.isascii() for prompt in prompts))
        self.assertFalse((ROOT / "plugins/mindtrain/skills/knowledge-trainer").exists())
        self.assertFalse((ROOT / "skills/mindtrain").exists())

        skill_path = ROOT / "plugins/mindtrain/skills/mindtrain/SKILL.md"
        frontmatter = skill_path.read_text().split("---", 2)[1]
        self.assertEqual("mindtrain", yaml.safe_load(frontmatter)["name"])

    def test_bridge_exposes_configuration_and_training_tools(self):
        definitions = BRIDGE.tool_definitions()
        names = {definition["name"] for definition in definitions}
        self.assertIn("configure_mindtrain_instance", names)
        self.assertIn("get_mindtrain_configuration", names)
        self.assertEqual(BRIDGE.REMOTE_TOOL_NAMES, names - {
            "configure_mindtrain_instance", "get_mindtrain_configuration"
        } - BRIDGE.REFERENCE_TOOL_NAMES)
        self.assertIn("revise_saved_question", names)
        self.assertIn("delete_saved_question", names)
        self.assertIn("restore_saved_question", names)
        context = next(item for item in definitions if item["name"] == "get_question_revision_context")
        self.assertEqual(context["inputSchema"]["required"], ["questionId"])
        self.assertIn("reject_generated_question", names)
        self.assertIn("preview_knowledge_catalog_import", names)
        self.assertIn("list_knowledge_domains", names)
        self.assertIn("get_knowledge_catalog_tree", names)
        self.assertIn("search_knowledge_topics", names)
        self.assertIn("preview_training_domain", names)
        self.assertIn("confirm_training_domain", names)
        self.assertIn("sync_reference_library", names)
        session_tool = next(item for item in definitions if item["name"] == "create_training_session")
        self.assertNotIn("java-backend", json.dumps(session_tool))
        self.assertIn("multiple domains", json.dumps(session_tool))

    def test_skill_documents_dialogue_and_local_catalog_workflows(self):
        skill_root = ROOT / "plugins/mindtrain/skills/mindtrain"
        skill = (skill_root / "SKILL.md").read_text()
        catalog = (skill_root / "references/knowledge-catalog.md").read_text()
        local = (skill_root / "references/reference-library.md").read_text()

        self.assertIn("ai_dialogue", skill)
        self.assertIn("list_knowledge_domains", catalog)
        self.assertIn("multiple root topics", catalog)
        self.assertIn("confirm_training_domain", local)

    def test_url_requires_https_for_non_local_instances(self):
        self.assertEqual(
            "https://train.example.com/mcp",
            BRIDGE.normalize_url("https://train.example.com"),
        )
        self.assertEqual(
            "http://127.0.0.1:8787/mcp",
            BRIDGE.normalize_url("http://127.0.0.1:8787/mcp"),
        )
        with self.assertRaisesRegex(ValueError, "HTTPS is required"):
            BRIDGE.normalize_url("http://train.example.com/mcp")

    def test_configuration_is_saved_with_private_permissions_and_never_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "mindtrain" / "plugin.json"
            with patch.dict(os.environ, {"MINDTRAIN_PLUGIN_CONFIG": str(path)}):
                compatibility = {
                    "status": "compatible", "pluginVersion": BRIDGE.PLUGIN_VERSION,
                    "serverVersion": "0.2.0-SNAPSHOT", "contractVersion": 1,
                    "minimumPluginVersion": "0.2.0", "versionMatch": True,
                }
                with patch.object(BRIDGE, "verify_config", return_value=compatibility):
                    result = BRIDGE.call_tool(
                        "configure_mindtrain_instance",
                        {"url": "https://train.example.com/mcp", "token": "secret-token"},
                    )
                    status = BRIDGE.configuration_status()

                self.assertFalse(result["isError"])
                self.assertEqual("compatible", result["structuredContent"]["compatibility"]["status"])
                self.assertEqual("secret-token", BRIDGE.load_config()["token"])
                self.assertTrue(status["configured"])
                self.assertEqual("compatible", status["compatibility"]["status"])
                self.assertNotIn("token", status)
                if os.name != "nt":
                    self.assertEqual(stat.S_IRUSR | stat.S_IWUSR, stat.S_IMODE(path.stat().st_mode))

    def test_plugin_and_server_compatibility_is_checked_both_ways(self):
        compatible = {
            "serverInfo": {"name": "mindtrain-trainer-mcp", "version": "0.2.1"},
            "_meta": {"mindtrainCompatibility": {
                "contractVersion": BRIDGE.CONTRACT_VERSION,
                "minimumPluginVersion": "0.2.0",
            }},
        }
        with patch.object(BRIDGE, "remote_request", return_value=compatible) as request:
            result = BRIDGE.verify_config({"url": "https://train.example.com/mcp", "token": "secret"})
        self.assertEqual("compatible_version_difference", result["status"])
        self.assertIn("warning", result)
        self.assertEqual(BRIDGE.PLUGIN_VERSION, request.call_args.args[2]["clientInfo"]["version"])

        incompatible = {
            **compatible,
            "_meta": {"mindtrainCompatibility": {
                "contractVersion": BRIDGE.CONTRACT_VERSION + 1,
                "minimumPluginVersion": "0.2.0",
            }},
        }
        with patch.object(BRIDGE, "remote_request", return_value=incompatible):
            with self.assertRaisesRegex(ValueError, "契约版本"):
                BRIDGE.verify_config({"url": "https://train.example.com/mcp", "token": "secret"})

    def test_remote_calls_send_plugin_and_contract_versions(self):
        class Response:
            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def read(self):
                return b'{"jsonrpc":"2.0","id":1,"result":{}}'

        captured = {}

        def open_request(request, timeout):
            captured["headers"] = dict(request.header_items())
            return Response()

        with patch.object(BRIDGE._OPENER, "open", side_effect=open_request):
            BRIDGE.remote_request({"url": "https://train.example.com/mcp", "token": "secret"}, "ping")

        self.assertEqual(BRIDGE.PLUGIN_VERSION, captured["headers"]["X-mindtrain-plugin-version"])
        self.assertEqual(str(BRIDGE.CONTRACT_VERSION), captured["headers"]["X-mindtrain-contract-version"])

    def test_write_tools_declare_idempotency_key_matching_trainer_mcp(self):
        java = (
            ROOT / "apps/trainer-mcp/src/main/java/io/github/shigella520/mindtrain/mcp/TrainerTools.java"
        ).read_text()
        java_block = re.search(r"WRITE_TOOLS = java\.util\.Set\.of\((.*?)\);", java, re.S).group(1)
        self.assertEqual(set(re.findall(r'"([a-z_]+)"', java_block)), BRIDGE.REMOTE_WRITE_TOOL_NAMES)
        self.assertTrue(BRIDGE.REMOTE_WRITE_TOOL_NAMES <= BRIDGE.REMOTE_TOOL_NAMES)
        for definition in BRIDGE.tool_definitions():
            declared = "idempotencyKey" in definition["inputSchema"]["properties"]
            self.assertEqual(definition["name"] in BRIDGE.REMOTE_WRITE_TOOL_NAMES, declared, definition["name"])

    def test_write_retries_reuse_one_generated_idempotency_key(self):
        calls = []

        def flaky(config, method, params=None, timeout=15):
            calls.append(params)
            if len(calls) < 3:
                raise BRIDGE.RetryableRemoteError("timed out")
            return {"isError": False}

        with patch.object(BRIDGE, "remote_request", side_effect=flaky):
            result = BRIDGE.call_remote_tool({}, "submit_choice_answer", {"assignmentId": "a1", "answer": "A"},
                                             sleep=lambda _: None)
        self.assertEqual({"isError": False}, result)
        keys = {call["arguments"]["idempotencyKey"] for call in calls}
        self.assertEqual(1, len(keys))
        self.assertTrue(next(iter(keys)).startswith("bridge-"))

        calls.clear()
        with patch.object(BRIDGE, "remote_request", side_effect=BRIDGE.RetryableRemoteError("down")):
            with self.assertRaisesRegex(ValueError, "idempotencyKey=caller-key"):
                BRIDGE.call_remote_tool({}, "finish_training_session",
                                        {"sessionId": "s1", "idempotencyKey": "caller-key"}, sleep=lambda _: None)

        with patch.object(BRIDGE, "remote_request", side_effect=ValueError("rejected")) as request:
            with self.assertRaisesRegex(ValueError, "rejected"):
                BRIDGE.call_remote_tool({}, "submit_choice_answer", {"assignmentId": "a1", "answer": "A"},
                                        sleep=lambda _: None)
        self.assertEqual(1, request.call_count)

        with patch.object(BRIDGE, "remote_request", side_effect=BRIDGE.RetryableRemoteError("down")) as request:
            with self.assertRaises(ValueError):
                BRIDGE.call_remote_tool({}, "get_learning_report", {}, sleep=lambda _: None)
        self.assertEqual(1, request.call_count)
        self.assertNotIn("idempotencyKey", request.call_args.args[2]["arguments"])

    def test_remote_requests_do_not_follow_redirects(self):
        redirect = BRIDGE.HTTPError("https://train.example.com/mcp", 302, "Found", {}, None)
        with patch.object(BRIDGE._OPENER, "open", side_effect=redirect):
            with self.assertRaisesRegex(ValueError, "redirected"):
                BRIDGE.remote_request({"url": "https://train.example.com/mcp", "token": "secret"}, "ping")
        handler = BRIDGE._RejectRedirects()
        request = BRIDGE.Request("https://train.example.com/mcp", headers={"Authorization": "Bearer secret"})
        with self.assertRaises(BRIDGE.HTTPError):
            handler.redirect_request(request, None, 301, "Moved", {}, "http://evil.example.com/mcp")

    def test_stdio_server_survives_malformed_requests(self):
        lines = ["[1, 2]\n", '{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"x","arguments":null}}\n',
                 '{"jsonrpc":"2.0","id":6,"method":"ping"}\n']
        output = []
        with patch.object(BRIDGE.sys, "stdin", lines), patch.object(BRIDGE.sys.stdout, "write", output.append), \
                patch.object(BRIDGE.sys.stdout, "flush", lambda: None):
            BRIDGE.run_stdio_server()
        responses = [json.loads(line) for line in output]
        self.assertEqual(-32600, responses[0]["error"]["code"])
        self.assertIsNone(responses[0]["id"])
        self.assertEqual(-32602, responses[1]["error"]["code"])
        self.assertEqual(5, responses[1]["id"])
        self.assertEqual({}, responses[2]["result"])

    def test_stdio_json_rpc_error_codes(self):
        def respond(payload):
            return BRIDGE.handle_line(payload if isinstance(payload, str) else json.dumps(payload))

        self.assertEqual(-32700, respond("{not json")["error"]["code"])
        self.assertIsNone(respond("{not json")["id"])
        self.assertEqual(-32600, respond([{"jsonrpc": "2.0", "id": 1, "method": "ping"}])["error"]["code"])
        self.assertEqual(-32600, respond({"id": 2, "method": "ping"})["error"]["code"])
        self.assertEqual(-32600, respond({"jsonrpc": "2.0", "id": {"x": 1}, "method": "ping"})["error"]["code"])
        self.assertEqual(-32601, respond({"jsonrpc": "2.0", "id": 3, "method": "resources/list"})["error"]["code"])
        self.assertEqual(-32602, respond({"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": []})["error"]["code"])
        self.assertEqual(-32602, respond({"jsonrpc": "2.0", "id": 5, "method": "tools/call",
                                          "params": {"name": "get_learning_report", "arguments": [1]}})["error"]["code"])
        self.assertEqual(-32602, respond({"jsonrpc": "2.0", "id": 6, "method": "tools/call",
                                          "params": {"name": "nope"}})["error"]["code"])
        self.assertIsNone(respond({"jsonrpc": "2.0", "method": "notifications/initialized"}))
        self.assertIsNone(respond("   \n"))
        with patch.object(BRIDGE, "call_tool", side_effect=RuntimeError("boom")):
            failed = respond({"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "get_learning_report"}})
        self.assertEqual(-32603, failed["error"]["code"])
        self.assertEqual(7, failed["id"])

    def test_initialize_negotiates_protocol_version(self):
        for version in ("2025-06-18", "2025-03-26", "2024-11-05"):
            result = BRIDGE.handle_request({"method": "initialize", "params": {"protocolVersion": version}})
            self.assertEqual(version, result["protocolVersion"])
        self.assertEqual("2025-06-18", BRIDGE.handle_request(
            {"method": "initialize", "params": {"protocolVersion": "1999-01-01"}})["protocolVersion"])
        self.assertEqual("2025-06-18", BRIDGE.handle_request({"method": "initialize"})["protocolVersion"])

    def test_remote_tool_definitions_equal_golden_contract(self):
        golden = json.loads((ROOT / "contracts/mcp/trainer-tools.json").read_text(encoding="utf-8"))
        remote = [item for item in BRIDGE.tool_definitions() if item["name"] in BRIDGE.REMOTE_TOOL_NAMES]
        self.assertEqual([item["name"] for item in golden], [item["name"] for item in remote])
        for expected, actual in zip(golden, remote):
            self.assertEqual(expected, actual, expected["name"])
        self.assertEqual(BRIDGE.REMOTE_TOOL_NAMES, {item["name"] for item in golden})

    def test_http_error_body_is_kept_sanitized_and_without_token(self):
        import io

        body = ("<html>\n<b>502 Bad Gateway</b> nginx token=secret-token Authorization: Bearer abc.def "
                + "x" * 1000 + "</html>").encode("utf-8")
        failure = BRIDGE.HTTPError("https://train.example.com/mcp", 502, "Bad Gateway", {}, io.BytesIO(body))
        with patch.object(BRIDGE._OPENER, "open", side_effect=failure):
            with self.assertRaises(BRIDGE.RetryableRemoteError) as caught:
                BRIDGE.remote_request({"url": "https://train.example.com/mcp", "token": "secret-token"}, "ping")
        message = str(caught.exception)
        self.assertIn("HTTP 502: <html> <b>502 Bad Gateway</b> nginx", message)
        self.assertNotIn("secret-token", message)
        self.assertNotIn("abc.def", message)
        self.assertLess(len(message), 400)

        failure = BRIDGE.HTTPError("https://train.example.com/mcp", 400, "Bad Request", {}, io.BytesIO(b'{"error":"x"}'))
        with patch.object(BRIDGE._OPENER, "open", side_effect=failure):
            with self.assertRaisesRegex(ValueError, r'HTTP 400: \{"error":"x"\}'):
                BRIDGE.remote_request({"url": "https://train.example.com/mcp", "token": "t"}, "ping")

    def test_compatibility_check_is_cached_and_invalidated(self):
        config = {"url": "https://train.example.com/mcp", "token": "secret"}
        compatible = {"status": "compatible"}
        now = [100.0]
        BRIDGE.invalidate_compatibility_cache()
        with patch.object(BRIDGE, "verify_config", return_value=compatible) as verify:
            BRIDGE.cached_verify_config(config, clock=lambda: now[0])
            BRIDGE.cached_verify_config(config, clock=lambda: now[0])
            self.assertEqual(1, verify.call_count)
            BRIDGE.cached_verify_config(dict(config, token="other"), clock=lambda: now[0])
            self.assertEqual(2, verify.call_count)
            now[0] += BRIDGE.COMPATIBILITY_CACHE_SECONDS + 1
            BRIDGE.cached_verify_config(dict(config, token="other"), clock=lambda: now[0])
            self.assertEqual(3, verify.call_count)

        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "plugin.json"
            BRIDGE.save_config(config["url"], config["token"], path)
            BRIDGE.invalidate_compatibility_cache()
            with patch.dict(os.environ, {"MINDTRAIN_PLUGIN_CONFIG": str(path)}), \
                    patch.object(BRIDGE, "verify_config", return_value=compatible) as verify, \
                    patch.object(BRIDGE, "call_remote_tool", return_value={"isError": False}) as remote:
                BRIDGE.call_tool("get_learning_report", {})
                BRIDGE.call_tool("get_learning_report", {})
                self.assertEqual(1, verify.call_count)
                self.assertEqual(2, remote.call_count)
                remote.side_effect = ValueError("MindTrain returned HTTP 500")
                self.assertTrue(BRIDGE.call_tool("get_learning_report", {})["isError"])
                remote.side_effect = None
                BRIDGE.call_tool("get_learning_report", {})
                self.assertEqual(2, verify.call_count)
        BRIDGE.invalidate_compatibility_cache()

    def test_structured_content_is_always_an_object(self):
        wrapped = BRIDGE.normalize_remote_result(
            {"content": [{"type": "text", "text": "[]"}], "structuredContent": [{"id": "java"}], "isError": False})
        self.assertEqual({"items": [{"id": "java"}]}, wrapped["structuredContent"])
        unchanged = {"structuredContent": {"items": []}, "isError": False}
        self.assertIs(unchanged, BRIDGE.normalize_remote_result(unchanged))
        self.assertEqual({"value": 3}, BRIDGE.content_result(3)["structuredContent"])

    def test_configure_accepts_token_from_environment_or_file_without_echoing_it(self):
        compatibility = {"status": "compatible"}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "plugin.json"
            token_file = root / "token.txt"
            token_file.write_text("file-secret\n", encoding="utf-8")
            environment = {"MINDTRAIN_PLUGIN_CONFIG": str(config), "MINDTRAIN_TEST_TOKEN": "env-secret"}
            with patch.dict(os.environ, environment), patch.object(BRIDGE, "verify_config", return_value=compatibility):
                result = BRIDGE.call_tool(CONFIGURE, {"url": "https://train.example.com/mcp",
                                                      "tokenEnv": "MINDTRAIN_TEST_TOKEN"})
                self.assertFalse(result["isError"])
                self.assertEqual("tokenEnv", result["structuredContent"]["tokenSource"])
                self.assertNotIn("warning", result["structuredContent"])
                self.assertEqual("env-secret", BRIDGE.load_config()["token"])
                self.assertNotIn("env-secret", json.dumps(result))

                result = BRIDGE.call_tool(CONFIGURE, {"url": "https://train.example.com/mcp",
                                                      "tokenFile": str(token_file)})
                self.assertFalse(result["isError"])
                self.assertEqual("file-secret", BRIDGE.load_config()["token"])
                self.assertNotIn("file-secret", json.dumps(result))

                legacy = BRIDGE.call_tool(CONFIGURE, {"url": "https://train.example.com/mcp", "token": "chat-secret"})
                self.assertIn("warning", legacy["structuredContent"])
                self.assertNotIn("chat-secret", json.dumps(legacy))

                for arguments in (
                    {"url": "https://train.example.com/mcp"},
                    {"url": "https://train.example.com/mcp", "tokenEnv": "MISSING_VAR_FOR_TEST"},
                    {"url": "https://train.example.com/mcp", "tokenEnv": "looks like a token!"},
                    {"url": "https://train.example.com/mcp", "tokenFile": "relative.txt"},
                    {"url": "https://train.example.com/mcp", "tokenEnv": "MINDTRAIN_TEST_TOKEN", "token": "x-secret"},
                ):
                    failed = BRIDGE.call_tool(CONFIGURE, arguments)
                    self.assertTrue(failed["isError"], arguments)
                    self.assertNotIn("secret", json.dumps(failed).replace("MINDTRAIN", ""), arguments)

        configure = next(item for item in BRIDGE.tool_definitions() if item["name"] == CONFIGURE)
        self.assertEqual(["url"], configure["inputSchema"]["required"])
        self.assertTrue({"token", "tokenEnv", "tokenFile"} <= set(configure["inputSchema"]["properties"]))

    def test_skill_validator_flags_unknown_tools_and_leaking_answer_examples(self):
        spec = importlib.util.spec_from_file_location("validate_skill", ROOT / "scripts/validate-skill.py")
        validator = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(validator)
        skill_dir = ROOT / "plugins/mindtrain/skills/mindtrain"
        names = validator.load_bridge_tool_names(skill_dir)
        self.assertEqual({item["name"] for item in BRIDGE.tool_definitions()}, names)
        self.assertEqual(["get_question_text"], validator.unknown_tool_references(
            "Call `get_question_text` then `submit_choice_answer`; status `no_available_items`.", names))
        for leaking in ("请回复选项，例如：A,C", '回复 AB 即可', 'Reply with letters, e.g. "AC".',
                        "比如 B、D", "for example A, C", "输入 A"):
            self.assertTrue(validator.answer_example_leaks(leaking), leaking)
        for neutral in ("请回复选项字母，可用逗号分隔。", "show only the stem and A-D options",
                        "Core accepts A–D (case-insensitive) or numeric aliases 1=A, 2=B",
                        "for example Docker", "回复选项字母"):
            self.assertEqual([], validator.answer_example_leaks(neutral), neutral)
        for document in validator.skill_documents(skill_dir):
            content = document.read_text(encoding="utf-8")
            self.assertEqual([], validator.unknown_tool_references(content, names), document.name)
            self.assertEqual([], validator.answer_example_leaks(content), document.name)

    def test_save_config_does_not_require_fchmod(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "plugin.json"
            with patch.object(BRIDGE.os, "fchmod", side_effect=AttributeError("unavailable"), create=True):
                BRIDGE.save_config("https://train.example.com/mcp", "secret", path)
            self.assertEqual("secret", json.loads(path.read_text())["token"])
            if os.name != "nt":
                self.assertEqual(stat.S_IRUSR | stat.S_IWUSR, stat.S_IMODE(path.stat().st_mode))

    def test_local_reference_library_indexes_searches_and_stays_private(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            library = root / "notes"
            library.mkdir()
            (library / "guide.md").write_text(
                "# Raft consensus\n\nA leader replicates log entries to followers.", encoding="utf-8"
            )
            (library / "notes.txt").write_text("Quorum requires a majority.", encoding="utf-8")
            (library / ".secret.txt").write_text("do not index", encoding="utf-8")
            config = root / "config" / "plugin.json"
            cache = root / "cache"
            environment = {"MINDTRAIN_PLUGIN_CONFIG": str(config), "MINDTRAIN_PLUGIN_CACHE": str(cache)}
            with patch.dict(os.environ, environment), patch.object(
                BRIDGE, "reference_runtime_python", return_value=Path("/unused/python")
            ):
                configured = BRIDGE.call_tool("configure_reference_library", {
                    "libraryId": "distributed-notes", "path": str(library), "makeDefault": True
                })
                self.assertFalse(configured["isError"])
                synced = BRIDGE.call_tool("sync_reference_library", {"libraryId": "distributed-notes"})
                self.assertEqual(2, synced["structuredContent"]["documentCount"])
                matches = BRIDGE.call_tool("search_reference_library", {
                    "libraryId": "distributed-notes", "query": "Raft"
                })["structuredContent"]["matches"]
                self.assertEqual("guide.md", matches[0]["relativePath"])
                self.assertTrue(matches[0]["url"].startswith("mindtrain-local://distributed-notes/"))
                self.assertNotIn(str(library), json.dumps(matches))
                excerpt = BRIDGE.call_tool("read_reference_document", {
                    "libraryId": "distributed-notes", "relativePath": "guide.md", "maxCharacters": 30
                })["structuredContent"]
                self.assertLessEqual(len(excerpt["content"]), 30)
                rejected = BRIDGE.call_tool("read_reference_document", {
                    "libraryId": "distributed-notes", "relativePath": "../secret.txt"
                })
                self.assertTrue(rejected["isError"])

                stored = json.loads(config.read_text())
                self.assertEqual(str(library.resolve()), stored["referenceLibraries"][0]["path"])
                listed = BRIDGE.call_tool("list_reference_libraries", {})
                self.assertNotIn(str(library), json.dumps(listed))

    def test_reference_parser_lock_and_worker_are_packaged(self):
        scripts = ROOT / "plugins/mindtrain/scripts"
        lock = (scripts / "reference-requirements.lock").read_text()
        self.assertIn("pypdf==", lock)
        self.assertIn("python-docx==", lock)
        self.assertIn("python-pptx==", lock)
        self.assertTrue((scripts / "reference_worker.py").is_file())

    def test_reference_worker_extracts_pdf_docx_and_pptx(self):
        from docx import Document
        from pptx import Presentation
        from pypdf import PdfWriter

        worker = ROOT / "plugins/mindtrain/scripts/reference_worker.py"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            docx_path = root / "guide.docx"
            document = Document()
            document.add_heading("DOCX knowledge", level=1)
            document.add_paragraph("Document body")
            document.save(docx_path)

            pptx_path = root / "slides.pptx"
            presentation = Presentation()
            slide = presentation.slides.add_slide(presentation.slide_layouts[5])
            slide.shapes.title.text = "PPTX knowledge"
            presentation.save(pptx_path)

            pdf_path = root / "scan.pdf"
            writer = PdfWriter()
            writer.add_blank_page(width=200, height=200)
            with pdf_path.open("wb") as handle:
                writer.write(handle)

            extracted = {}
            for path in (docx_path, pptx_path, pdf_path):
                completed = subprocess.run(
                    [sys.executable, str(worker), str(path)], check=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                )
                extracted[path.suffix] = json.loads(completed.stdout)

            self.assertIn("DOCX knowledge", extracted[".docx"]["text"])
            self.assertIn("PPTX knowledge", extracted[".pptx"]["text"])
            self.assertIn("OCR is not enabled", extracted[".pdf"]["warning"])


if __name__ == "__main__":
    unittest.main()

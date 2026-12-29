"""Host-side tests for the Python runtime embedded in the APK."""

from __future__ import annotations

import collections
import hashlib
import io
import json
import os
import socket
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import uuid
from http.client import HTTPConnection
from pathlib import Path
from unittest import mock


REPOSITORY = Path(__file__).resolve().parents[2]
RUNTIME_ROOT = REPOSITORY / "app" / "src" / "main" / "assets" / "runtime"
TEST_ROOT = Path(tempfile.mkdtemp(prefix="pideck-runtime-tests-"))
os.environ["PIDECK_HOME"] = str(TEST_ROOT / "home")
os.environ["PREFIX"] = str(TEST_ROOT / "prefix")
sys.path.insert(0, str(RUNTIME_ROOT))

from pideck_runtime import bridge, common, launcher, model_store, server_supervisor  # noqa: E402


def operation_id() -> str:
    return str(uuid.uuid4())


def session_v7() -> str:
    return "01890f76-e8b2-7cc2-98c8-8c4a7ef8d123"


def tiny_model(content: bytes, expected_sha: str | None = None) -> dict:
    return {
        "id": "fixture-model",
        "title": "Fixture",
        "tier": "NANO",
        "status": "EXPERIMENTAL",
        "license": {"spdx": "Apache-2.0"},
        "source": {
            "repository": "example/fixture-model",
            "revision": "a" * 40,
            "provenanceStatus": "INCOMPLETE",
        },
        "artifact": {
            "file": "fixture.gguf",
            "bytes": len(content),
            "sha256": expected_sha or hashlib.sha256(content).hexdigest(),
        },
        "runtime": {
            "serverFlavor": "stock",
            "minimumLlamaCppVersion": "b13159",
            "recommendedContext": 1024,
            "maximumTestedContext": 2048,
            "parallelSlots": 1,
            "requiresJinja": True,
            "reasoningMode": "off",
            "serverArgs": [],
        },
        "sampling": {
            "temperature": 0.7,
            "topP": 0.8,
            "topK": 20,
            "minP": 0.0,
            "presencePenalty": 1.5,
        },
        "agent": {"maxTokens": 256},
    }


def install_catalog(model: dict) -> None:
    common.ensure_private_layout()
    common.atomic_write_json(
        common.BASE / "runtime" / "models-v2.json",
        {"schemaVersion": 2, "catalogVersion": "test", "models": [model]},
    )


class FakeProcess:
    def poll(self) -> None:
        return None


class FakeChild:
    def __init__(self, stop_result: bool = True) -> None:
        self.process = FakeProcess()
        self.sent: list[dict] = []
        self.stopped = False
        self.stop_result = stop_result

    def start(self) -> None:
        return

    def send(self, value: dict) -> None:
        self.sent.append(value)

    def stop(self) -> bool:
        self.stopped = True
        return self.stop_result


def fake_bridge() -> bridge.PiDeckBridge:
    value = object.__new__(bridge.PiDeckBridge)
    value.config = {
        "schemaVersion": 1,
        "modelId": "fixture-model",
        "accessProfile": "confirm_changes",
        "agentMode": "agent",
        "sessionId": operation_id(),
    }
    value.token = bridge.validated_token(
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    )
    value.bridge_instance_id = operation_id()
    value.session_id = value.config["sessionId"]
    value.journal = bridge.EventJournal(value.bridge_instance_id)
    value._lock = threading.RLock()
    value._shutdown = threading.Event()
    value.active_operation_id = None
    value.active_operation_kind = None
    value.abort_requested = False
    value.last_answer = ""
    value.active_failed_reason = None
    value.recoverable_pi_failure = None
    value.answer_retry_count = 0
    value.answer_retry_request_id = None
    value.answer_retry_message = None
    value.answer_retry_exhausted = False
    value.single_letter_answer_allowed = False
    value.multiword_answer_required = False
    value.required_live_tools = frozenset()
    value.successful_live_tools = set()
    value.web_failures = 0
    value.web_status = ""
    value.turn_output_tokens = 0
    value.turn_decode_seconds = 0.0
    value._message_output_started_monotonic = None
    value._last_assistant_message_end_fingerprint = None
    value._pending_output_delta = []
    value._pending_output_delta_bytes = 0
    value._last_output_delta_flush_monotonic = None
    value._output_delta_emitted = False
    value._output_delta_timer = None
    value._output_delta_timer_generation = 0
    value.pending_approvals = {}
    value.pending_new_session = None
    value.seen_commands = collections.OrderedDict()
    value.last_client_seen = time.monotonic()
    value.context_window = 1024
    value.session_stats = bridge.bounded_session_stats(None, value.context_window)
    value.plan_ledger = bridge.empty_plan_ledger()
    value.last_terminal_event = None
    value.last_terminal_operation_id = None
    value.compacting = False
    value.compaction_reason = None
    value._stats_request_id = None
    value._stats_request_counter = 0
    value.child = FakeChild()
    return value


class AutonomousGrantTest(unittest.TestCase):
    def test_grant_is_required_and_bounded(self) -> None:
        now = 1_000_000
        expires = now + bridge.MAX_AUTONOMOUS_GRANT_MS
        self.assertEqual(
            expires,
            bridge.autonomous_until_ms("autonomous", expires, now_ms=now),
        )
        with self.assertRaises(common.PiDeckError):
            bridge.autonomous_until_ms("autonomous", 0, now_ms=now)
        with self.assertRaises(common.PiDeckError):
            bridge.autonomous_until_ms("autonomous", expires + 1, now_ms=now)

    def test_live_bridge_renews_autonomous_grant_in_place(self) -> None:
        value = fake_bridge()
        value.config["accessProfile"] = "autonomous"
        value.config["autonomousUntilMs"] = 1
        renewed = int(time.time() * 1000) + bridge.MAX_AUTONOMOUS_GRANT_MS - 60_000
        result = value.renew_grant({
            "schemaVersion": 1,
            "accessProfile": "autonomous",
            "autonomousUntilMs": renewed,
        })
        self.assertEqual({"autonomousUntilMs": renewed}, result)
        self.assertEqual(renewed, value.config["autonomousUntilMs"])
        self.assertTrue(bridge.autonomous_prompt_allowed(value.config))
        self.assertEqual([], value.child.sent, "renewal must not touch Pi")

        for request in (
            {"schemaVersion": 1, "accessProfile": "confirm_changes",
             "autonomousUntilMs": renewed},
            {"schemaVersion": 1, "accessProfile": "autonomous",
             "autonomousUntilMs": renewed + bridge.MAX_AUTONOMOUS_GRANT_MS},
            {"schemaVersion": 1, "accessProfile": "autonomous", "autonomousUntilMs": 5},
            {"schemaVersion": 2, "accessProfile": "autonomous",
             "autonomousUntilMs": renewed},
        ):
            with self.assertRaises(common.PiDeckError):
                value.renew_grant(request)
        self.assertEqual(renewed, value.config["autonomousUntilMs"])

        confirm = fake_bridge()
        with self.assertRaises(common.PiDeckError) as raised:
            confirm.renew_grant({
                "schemaVersion": 1,
                "accessProfile": "autonomous",
                "autonomousUntilMs": renewed,
            })
        self.assertEqual("GRANT_PROFILE_MISMATCH", raised.exception.code)

    def test_expired_bridge_rejects_new_prompts(self) -> None:
        config = {
            "accessProfile": "autonomous",
            "autonomousUntilMs": 2_000_000,
        }
        self.assertTrue(bridge.autonomous_prompt_allowed(config, now_ms=1_999_999))
        self.assertFalse(bridge.autonomous_prompt_allowed(config, now_ms=2_000_000))
        self.assertTrue(bridge.autonomous_prompt_allowed(
            {"accessProfile": "confirm_changes"}, now_ms=9_999_999
        ))


class RuntimeTestCase(unittest.TestCase):
    def test_session_checkpoint_restores_only_safe_counters_as_estimated(self) -> None:
        session = operation_id()
        common.ensure_private_layout()
        common.atomic_write_json(
            bridge.SESSION_CHECKPOINT,
            {
                "schemaVersion": 1,
                "sessionId": session,
                "lastTerminalEvent": "TURN_COMPLETED",
                "lastOperationId": operation_id(),
                "sessionStats": {
                    "userMessages": 3,
                    "contextUsage": {"tokens": 700},
                    "prompt": "must not survive",
                },
                "planLedger": {
                    "schemaVersion": 1,
                    "phase": "executing",
                    "goal": "repair parser",
                    "items": [
                        {"step": 9, "text": "read the parser", "status": "verified"},
                        {"step": 9, "text": "run its tests", "status": "active"},
                    ],
                },
            },
        )
        stats, event, last_operation = bridge.load_session_checkpoint(session, 1_000)
        self.assertEqual(3, stats["userMessages"])
        self.assertEqual(700, stats["contextUsage"]["tokens"])
        self.assertTrue(stats["contextUsage"]["estimated"])
        self.assertNotIn("prompt", stats)
        self.assertEqual("TURN_COMPLETED", event)
        self.assertIsNotNone(last_operation)
        ledger = bridge.load_plan_ledger(session)
        self.assertEqual("blocked", ledger["phase"])
        self.assertEqual([1, 2], [item["step"] for item in ledger["items"]])
        self.assertEqual(
            ["done_unverified", "blocked"], [item["status"] for item in ledger["items"]]
        )
        self.assertNotIn("prompt", ledger)

    def test_runtime_log_pump_retains_only_a_bounded_tail(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-log-") as directory:
            path = Path(directory) / "runtime.log"
            path.write_bytes(b"old:" + b"a" * 96)
            incoming = b"new:" + b"b" * 508
            common.pump_bounded_log(
                io.BytesIO(incoming),
                path,
                maximum_bytes=128,
                retain_bytes=32,
                overwrite=False,
            )
            content = path.read_bytes()
            self.assertLessEqual(len(content), 128)
            self.assertTrue(content.endswith(incoming[-96:]))

    def test_resolved_package_manifest_is_allowlisted_and_bounded(self) -> None:
        parsed = launcher.parse_resolved_packages(
            "nodejs=24.4.1-1\npython=3.14.0\nsecret=leak\n"
            "git=bad version with spaces\ntermux-exec=1:2.4.0-1\n"
        )
        self.assertEqual(
            {
                "nodejs": "24.4.1-1",
                "python": "3.14.0",
                "termux-exec": "1:2.4.0-1",
            },
            parsed,
        )

    def test_compact_agent_prompt_is_passed_as_text_not_as_a_path(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-base-prompt-") as directory:
            prompt = Path(directory) / "base.md"
            prompt.write_text("  compact instructions\n", encoding="utf-8")
            with mock.patch.object(bridge, "AGENT_BASE_PROMPT", prompt):
                value = bridge.agent_base_prompt()

        self.assertEqual("compact instructions", value)
        self.assertNotEqual(str(prompt), value)

    def test_fast_and_deep_models_select_matching_pi_thinking_semantics(self) -> None:
        fast = tiny_model(b"fast")
        deep = tiny_model(b"deep")
        deep["runtime"]["reasoningMode"] = "on"

        self.assertEqual("off", bridge.pi_thinking_level(fast))
        self.assertEqual("low", bridge.pi_thinking_level(deep))
        self.assertEqual("off", launcher.pi_thinking_level(fast))
        self.assertEqual("low", launcher.pi_thinking_level(deep))

    def test_bridge_can_rebind_after_exact_managed_restart(self) -> None:
        self.assertTrue(bridge.BridgeHttpServer.allow_reuse_address)

    def test_lfm_open_license_is_admitted_and_unknown_licenses_stay_rejected(self) -> None:
        model = tiny_model(b"fixture")
        model["license"] = {"spdx": "LicenseRef-LFM-Open-1.0"}
        model_store.validate_model(model)

        model["license"] = {"spdx": "LicenseRef-Unreviewed-1.0"}
        with self.assertRaises(common.PiDeckError):
            model_store.validate_model(model)

    def test_probe_requires_every_managed_extension_including_tool_router(self) -> None:
        compatibility = {
            "pi": {"version": "1.12.0"},
            "node": {"minimumVersion": "22.19.0"},
            "llamaCpp": {
                "owner": "android-native",
                "minimumVersion": "b13159",
                "maximumTestedVersion": "b13159",
            },
        }
        common.atomic_write_json(
            common.BASE / "runtime" / "compatibility.json", compatibility
        )
        required = (
            common.BASE / "runtime" / "models-v2.json",
            bridge.LOCAL_CACHE_EXTENSION,
            bridge.ADAPTIVE_THINKING_EXTENSION,
            bridge.SYSTEM_PROMPT_EXTENSION,
            bridge.HASHLINE_EXTENSION,
            bridge.SYNTAX_CHECK_EXTENSION,
            bridge.RUN_TESTS_EXTENSION,
            bridge.CONTEXT_GUARD_EXTENSION,
            bridge.WEB_TOOLS_EXTENSION,
            bridge.PLAN_LEDGER_EXTENSION,
            common.BASE / "runtime" / "pideck-permission-gate.ts",
        )
        for path in required:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("fixture\n", encoding="utf-8")

        versions = [
            mock.Mock(returncode=0, stdout="1.12.0\n"),
            mock.Mock(returncode=0, stdout="v22.19.0\n"),
            mock.Mock(returncode=0, stdout="Python 3.14.0\n"),
        ]
        with (
            mock.patch.object(launcher.subprocess, "run", side_effect=versions),
            mock.patch.object(launcher, "resolved_runtime_packages", return_value={}),
        ):
            incomplete = launcher.probe()
        self.assertFalse(incomplete["layoutReady"])
        self.assertEqual("INCOMPLETE", incomplete["state"])

        bridge.TOOL_ROUTER_EXTENSION.write_text("fixture\n", encoding="utf-8")
        versions = [
            mock.Mock(returncode=0, stdout="1.12.0\n"),
            mock.Mock(returncode=0, stdout="v22.19.0\n"),
            mock.Mock(returncode=0, stdout="Python 3.14.0\n"),
        ]
        with (
            mock.patch.object(launcher.subprocess, "run", side_effect=versions),
            mock.patch.object(launcher, "resolved_runtime_packages", return_value={}),
        ):
            ready = launcher.probe()
        self.assertTrue(ready["layoutReady"])
        self.assertEqual("READY", ready["state"])

    def test_probe_reads_linked_pi_version_without_starting_node(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-pi-link-") as directory:
            root = Path(directory)
            package = root / "pi" / "1.12.0" / "node_modules" / "@earendil-works" / "pi-coding-agent"
            (package / "dist" / "bundle").mkdir(parents=True)
            (package / "dist" / "bundle" / "cli.js").write_text("#!/usr/bin/env node\n", encoding="utf-8")
            manifest = package / "package.json"
            manifest.write_text(json.dumps(
                {"name": "@earendil-works/pi-coding-agent", "version": "1.12.0"}
            ), encoding="utf-8")
            dot_bin = package.parents[1] / ".bin"
            dot_bin.mkdir()
            (dot_bin / "pi").symlink_to("../@earendil-works/pi-coding-agent/dist/bundle/cli.js")
            link = root / "bin" / "pi"
            link.parent.mkdir()
            link.symlink_to(dot_bin / "pi")
            self.assertEqual("1.12.0", launcher.installed_pi_version(link))

            manifest.write_text(json.dumps(
                {"name": "someone-else", "version": "1.12.0"}
            ), encoding="utf-8")
            self.assertIsNone(launcher.installed_pi_version(link))
            manifest.write_text('{"name": "@earendil-works/pi-coding-agent"}', encoding="utf-8")
            self.assertIsNone(launcher.installed_pi_version(link))
            manifest.write_text("not json", encoding="utf-8")
            self.assertIsNone(launcher.installed_pi_version(link))
            (package / "dist" / "bundle" / "cli.js").unlink()
            self.assertIsNone(launcher.installed_pi_version(link), "a dangling link was trusted")
            self.assertIsNone(launcher.installed_pi_version(root / "missing"))

    def test_session_id_accepts_android_uuid4_and_pi_uuid7_only(self) -> None:
        uuid4 = operation_id()
        self.assertEqual(
            uuid4,
            common.require_session_id({"sessionId": uuid4}),
        )
        self.assertEqual(
            session_v7(),
            common.require_session_id({"sessionId": session_v7()}),
        )
        with self.assertRaises(common.PiDeckError):
            common.require_session_id(
                {"sessionId": "01890f76-e8b2-1cc2-98c8-8c4a7ef8d123"}
            )

    def setUp(self) -> None:
        shutil.rmtree(common.BASE, ignore_errors=True)
        common.ensure_private_layout()

    def test_exact_process_identity_and_pid_reuse_fixture(self) -> None:
        identifier = operation_id()
        arguments = [
            sys.executable,
            "-c",
            "import time; time.sleep(30)",
        ]
        environment = os.environ.copy()
        environment["PIDECK_OPERATION_ID"] = identifier
        process = subprocess.Popen(
            arguments,
            env=environment,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        try:
            metadata = common.metadata_for_process(
                process, arguments, identifier, Path(sys.executable).name
            )
            self.assertTrue(common.process_matches(metadata))
            partial_executable = dict(metadata)
            partial_executable["expectedExecutable"] = "py"
            self.assertFalse(common.process_matches(partial_executable))
            reused = dict(metadata)
            reused["procStartTicks"] += 1
            self.assertFalse(common.process_matches(reused))
            wrong_token = dict(metadata)
            wrong_token["operationId"] = operation_id()
            self.assertFalse(common.process_matches(wrong_token))
            self.assertTrue(
                common.terminate_exact(
                    metadata, interrupt_seconds=0.5, terminate_seconds=0.5
                )
            )
            process.wait(timeout=3)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=3)

    def test_private_install_is_atomic_read_only_and_idempotent(self) -> None:
        content = b"GGUF-fixture-content"
        model = tiny_model(content)
        install_catalog(model)
        source = TEST_ROOT / "incoming.gguf"
        source.write_bytes(content)
        with mock.patch.object(model_store, "_allowed_source", return_value=source):
            first = model_store.install_private(model["id"], str(source))
            second = model_store.install_private(model["id"], str(source))
        destination = model_store.private_model_path(model)
        self.assertEqual("READY", first["state"])
        self.assertFalse(first["idempotent"])
        self.assertTrue(second["idempotent"])
        self.assertEqual(content, destination.read_bytes())
        self.assertEqual(0o400, destination.stat().st_mode & 0o777)
        self.assertEqual(model["artifact"]["sha256"], first["sha256"])

    def test_private_install_source_allowlist_accepts_legacy_migration_only(self) -> None:
        incoming = TEST_ROOT / "Download" / "PiDeck" / "incoming"
        legacy = TEST_ROOT / "Download" / "PiDeck" / "models"
        outside = TEST_ROOT / "Download" / "other"
        for directory in (incoming, legacy, outside):
            directory.mkdir(parents=True, exist_ok=True)
        incoming_file = incoming / "new.gguf"
        legacy_file = legacy / "old.gguf"
        outside_file = outside / "outside.gguf"
        for file in (incoming_file, legacy_file, outside_file):
            file.write_bytes(b"GGUF")
        with mock.patch.object(
            model_store,
            "_managed_source_candidates",
            return_value=(incoming, legacy),
        ):
            self.assertEqual(
                incoming_file.resolve(), model_store._allowed_source(incoming_file)
            )
            self.assertEqual(
                legacy_file.resolve(), model_store._allowed_source(legacy_file)
            )
            with self.assertRaises(common.PiDeckError) as raised:
                model_store._allowed_source(outside_file)
        self.assertEqual("SOURCE_OUTSIDE_INCOMING", raised.exception.code)

    def test_private_install_sha_mismatch_never_commits(self) -> None:
        content = b"bad artifact"
        model = tiny_model(content, expected_sha="0" * 64)
        install_catalog(model)
        source = TEST_ROOT / "bad.gguf"
        source.write_bytes(content)
        with mock.patch.object(model_store, "_allowed_source", return_value=source):
            with self.assertRaises(common.PiDeckError) as raised:
                model_store.install_private(model["id"], str(source))
        self.assertEqual("SHA_MISMATCH", raised.exception.code)
        self.assertFalse(model_store.private_model_path(model).exists())
        self.assertEqual([], list(model_store.model_directory(model).glob(".*.tmp-*")))

    def test_interrupted_private_install_removes_stage_before_rename(self) -> None:
        content = b"GGUF" * 1024
        model = tiny_model(content)
        install_catalog(model)
        source = TEST_ROOT / "interrupted.gguf"
        source.write_bytes(content)
        with (
            mock.patch.object(model_store, "_allowed_source", return_value=source),
            mock.patch.object(model_store, "_write_all", side_effect=OSError("cut")),
        ):
            with self.assertRaises(OSError):
                model_store.install_private(model["id"], str(source))
        self.assertFalse(model_store.private_model_path(model).exists())
        self.assertEqual([], list(model_store.model_directory(model).glob(".*.tmp-*")))

    def test_server_arguments_and_exact_health(self) -> None:
        content = b"GGUF"
        model = tiny_model(content)
        arguments = server_supervisor.effective_server_arguments(
            model, Path("/private/model.gguf"), 99, 8080, "secret"
        )
        self.assertEqual("127.0.0.1", arguments[arguments.index("--host") + 1])
        self.assertEqual("8", arguments[arguments.index("-t") + 1])
        self.assertEqual("fixture-model", arguments[arguments.index("--alias") + 1])
        self.assertEqual("secret", arguments[arguments.index("--api-key") + 1])
        with mock.patch.object(
            server_supervisor,
            "_request_json",
            side_effect=[
                {"status": "ok"},
                {"data": [{"id": "fixture-model-extra"}]},
            ],
        ):
            with self.assertRaises(common.PiDeckError) as raised:
                server_supervisor.strict_health(8080, "fixture-model", "secret")
        self.assertEqual("WRONG_MODEL", raised.exception.code)

        unsafe = tiny_model(content)
        unsafe["runtime"]["serverArgs"] = ["--host=0.0.0.0"]
        with self.assertRaises(common.PiDeckError) as raised:
            server_supervisor.effective_server_arguments(
                unsafe, Path("/private/model.gguf"), 4, 8080, "secret"
            )
        self.assertEqual("INVALID_CATALOG", raised.exception.code)

        unsafe["runtime"]["serverArgs"] = ["--spec-type", "draft-mtp"]
        with self.assertRaises(common.PiDeckError) as raised:
            server_supervisor.effective_server_arguments(
                unsafe, Path("/private/model.gguf"), 4, 8080, "secret"
            )
        self.assertEqual("INVALID_CATALOG", raised.exception.code)

    def test_phone_sized_compaction_settings_preserve_unrelated_preferences(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["recommendedContext"] = 10_240
        model["agent"]["maxTokens"] = 1_536
        common.atomic_write_json(
            model_store.PI_SETTINGS_PATH,
            {
                "theme": "nord",
                "compaction": {
                    "enabled": False,
                    "reserveTokens": 16_384,
                    "keepRecentTokens": 20_000,
                    "customKey": "preserved",
                },
            },
        )
        common.atomic_write_json(
            model_store.PI_PROJECT_SETTINGS_PATH,
            {
                "projectPreference": "preserved",
                "compaction": {
                    "enabled": False,
                    "reserveTokens": 2_048,
                    "keepRecentTokens": 20_000,
                    "projectKey": "preserved",
                },
            },
        )

        managed = model_store.ensure_pi_compaction_settings(model)

        self.assertEqual(
            {
                "enabled": True,
                "reserveTokens": 5_632,
                "keepRecentTokens": 2_560,
            },
            managed,
        )
        saved = common.read_json(model_store.PI_SETTINGS_PATH)
        self.assertEqual("nord", saved["theme"])
        self.assertEqual("preserved", saved["compaction"]["customKey"])
        self.assertEqual(managed["reserveTokens"], saved["compaction"]["reserveTokens"])
        self.assertEqual(0o600, model_store.PI_SETTINGS_PATH.stat().st_mode & 0o777)
        project = common.read_json(model_store.PI_PROJECT_SETTINGS_PATH)
        self.assertEqual("preserved", project["projectPreference"])
        self.assertEqual("preserved", project["compaction"]["projectKey"])
        self.assertEqual(managed, {
            key: project["compaction"][key]
            for key in ("enabled", "reserveTokens", "keepRecentTokens")
        })
        self.assertEqual(
            0o600,
            model_store.PI_PROJECT_SETTINGS_PATH.stat().st_mode & 0o777,
        )

        advertised = model_store.pi_advertised_context_window(model)
        actual = model["runtime"]["recommendedContext"]
        max_tokens = model["agent"]["maxTokens"]
        self.assertEqual(14_336, advertised)
        self.assertEqual(actual - max_tokens, advertised - managed["reserveTokens"])

    def test_pi_compaction_does_not_create_absent_project_settings(self) -> None:
        model = tiny_model(b"GGUF")
        project_settings = model_store.PI_PROJECT_SETTINGS_PATH
        self.assertFalse(project_settings.exists())

        model_store.ensure_pi_compaction_settings(model)

        self.assertFalse(project_settings.exists())
        self.assertFalse(project_settings.parent.exists())

    def test_pi_compaction_rejects_project_settings_symlink_without_writing_target(self) -> None:
        model = tiny_model(b"GGUF")
        project_settings = model_store.PI_PROJECT_SETTINGS_PATH
        project_settings.parent.mkdir(parents=True)
        external = common.BASE / "external-pi-settings.json"
        original = b'{"compaction":{"reserveTokens":2048},"outside":true}'
        external.write_bytes(original)
        project_settings.symlink_to(external)

        with self.assertRaises(common.PiDeckError) as raised:
            model_store.ensure_pi_compaction_settings(model)

        self.assertEqual("INVALID_PROJECT_SETTINGS", raised.exception.code)
        self.assertTrue(project_settings.is_symlink())
        self.assertEqual(original, external.read_bytes())

    def test_pi_compaction_rejects_project_settings_symlink_directory(self) -> None:
        model = tiny_model(b"GGUF")
        project_directory = model_store.PI_PROJECT_SETTINGS_PATH.parent
        external_directory = common.BASE / "external-pi-directory"
        external_directory.mkdir()
        external_settings = external_directory / "settings.json"
        original = b'{"compaction":{"reserveTokens":2048},"outside":true}'
        external_settings.write_bytes(original)
        project_directory.symlink_to(external_directory, target_is_directory=True)

        with self.assertRaises(common.PiDeckError) as raised:
            model_store.ensure_pi_compaction_settings(model)

        self.assertEqual("INVALID_PROJECT_SETTINGS", raised.exception.code)
        self.assertTrue(project_directory.is_symlink())
        self.assertEqual(original, external_settings.read_bytes())

    def test_pi_compaction_rejects_workspace_symlink_without_external_write(self) -> None:
        model = tiny_model(b"GGUF")
        workspace = model_store.PI_PROJECT_SETTINGS_PATH.parents[1]
        workspace.rmdir()
        external_workspace = common.BASE / "external-workspace"
        external_settings = external_workspace / ".pi" / "settings.json"
        external_settings.parent.mkdir(parents=True)
        original = b'{"compaction":{"reserveTokens":2048},"outside":true}'
        external_settings.write_bytes(original)
        workspace.symlink_to(external_workspace, target_is_directory=True)

        with self.assertRaises(common.PiDeckError) as raised:
            model_store.ensure_pi_compaction_settings(model)

        self.assertEqual("INVALID_PROJECT_SETTINGS", raised.exception.code)
        self.assertTrue(workspace.is_symlink())
        self.assertEqual(original, external_settings.read_bytes())

    def test_pi_context_contract_preserves_output_room_for_4k_models(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["recommendedContext"] = 4_096
        model["agent"]["maxTokens"] = 1_024

        managed = model_store.ensure_pi_compaction_settings(model)

        self.assertEqual(8_192, model_store.pi_advertised_context_window(model))
        self.assertEqual(5_120, managed["reserveTokens"])
        self.assertEqual(1_024, managed["keepRecentTokens"])
        self.assertEqual(3_072, 8_192 - managed["reserveTokens"])

    def test_chat_mode_removes_tool_schema_from_pi_context(self) -> None:
        self.assertEqual(["--no-tools"], launcher._profile_arguments("autonomous", "chat"))
        confirm_tools = ",".join(
            launcher._profile_arguments("confirm_changes", "agent")
        )
        self.assertIn("pideck_bash", confirm_tools)
        self.assertIn("pideck_load_tools", confirm_tools)
        self.assertIn("web_research", confirm_tools)
        self.assertIn("code_nav", confirm_tools)
        self.assertIn("weather", confirm_tools)
        autonomous_tools = ",".join(
            launcher._profile_arguments("autonomous", "agent")
        )
        self.assertIn("pideck_load_tools", autonomous_tools)
        self.assertIn("web_research", autonomous_tools)
        self.assertIn("weather", autonomous_tools)
        read_only_tools = ",".join(
            launcher._profile_arguments("read_only", "agent")
        )
        self.assertIn("pideck_load_tools", read_only_tools)
        self.assertIn("web_research", read_only_tools)
        self.assertIn("code_nav", read_only_tools)
        self.assertIn("weather", read_only_tools)

    def test_news_routing_matches_the_tool_router(self) -> None:
        cases = json.loads((REPOSITORY / "tests/fixtures/news-routing.json").read_text())
        for group, prompts in cases.items():
            expected = frozenset({"web_research"}) if group == "web" else frozenset()
            for prompt in prompts:
                self.assertEqual(expected, bridge.required_live_tools(prompt), prompt)

    def test_explicit_live_data_request_detection_is_narrow(self) -> None:
        self.assertEqual(
            frozenset({"weather", "web_research"}),
            bridge.required_live_tools(
                "поищи в сети погоду в Москве и напиши здесь"
            ),
        )
        self.assertEqual(
            frozenset({"web_research"}),
            bridge.required_live_tools("Найди в интернете документацию Pi"),
        )
        self.assertEqual(
            frozenset({"web_research"}),
            bridge.required_live_tools("Какая текущая версия Pi?"),
        )
        for prompt in (
            "Объясни, почему меняется погода",
            "Найди TODO в проекте",
            "Расскажи о Москве",
            "Как приложение работает в сети?",
            "Сделай режим онлайн",
        ):
            self.assertEqual(frozenset(), bridge.required_live_tools(prompt))

    def test_markdown_only_answer_detection_preserves_real_short_answers(self) -> None:
        for invalid in ("**", "```", "##", "...", "[ ]", "~ ~"):
            self.assertTrue(bridge.is_degenerate_answer(invalid), invalid)
        for valid in ("Да.", "42", "C++", "✅", "a", ""):
            self.assertFalse(bridge.is_degenerate_answer(valid), valid)

    def test_single_letter_intent_detection_is_explicit_and_narrow(self) -> None:
        for prompt in (
            "Ответь одной буквой: A или B.",
            "Верни только один символ.",
            "Назови первую букву слова Москва.",
            "Какой вариант верен: A или B?",
            "Выбери: A или B.",
            "Reply with exactly one letter: Y or N.",
            "Return a single character.",
            "Choose A or B.",
            "Choose Ω or Ψ.",
            "Choose é or ñ.",
            "Выбери: 中 или 文.",
        ):
            self.assertTrue(bridge.allows_single_letter_answer(prompt), prompt)
        for prompt in (
            "Ответь кратко.",
            "Выбери лучший вариант.",
            "Return the answer only.",
            "Что находится в README?",
            "Объясни, почему one letter здесь недостаточно.",
            "Ответь, почему ответ одной буквой недостаточен.",
            "Do not answer with one letter; explain your reasoning.",
            "One letter answers are insufficient; explain.",
            "Выбери одну букву и объясни почему.",
            "Ответь одной буквой, а затем объясни.",
            "Choose one letter and explain why.",
            "Choose A or B and briefly explain why.",
            "Choose A or B; explain why.",
            "Choose A or B. Explain why.",
            "Выбери A или B и кратко объясни.",
            "Выбери A или B; объясни.",
            "Выбери A или B. Объясни.",
            "Choose A or B and provide an explanation.",
            "Choose A or B with justification.",
            "Выбери A или B с объяснением.",
            "Выбери A или B и дай обоснование.",
        ):
            self.assertFalse(bridge.allows_single_letter_answer(prompt), prompt)
        for prompt in (
            "Choose A or B; do not explain.",
            "Do not explain; answer with one letter.",
            "Choose A or B without explanation.",
            "Choose A or B; explanation is not required.",
            "Выбери A или B; не объясняй.",
            "Выбери A или B без объяснения.",
        ):
            self.assertTrue(bridge.allows_single_letter_answer(prompt), prompt)

    def test_single_unicode_letter_fragment_detection_handles_visual_wrappers(self) -> None:
        for fragment in ("О", "A", "**О**", "`A`", "é", "Ω", "中", "О\u200b", "A\u0301"):
            self.assertTrue(bridge.is_single_letter_fragment(fragment), fragment)
        for answer in ("Да", "A.", "42", "✅", "C++", ""):
            self.assertFalse(bridge.is_single_letter_fragment(answer), answer)

    def test_multiword_requirement_detection_is_explicit_and_narrow(self) -> None:
        for prompt in (
            "Give a complete sentence defining a bridge.",
            "Define a bridge.",
            "Describe the RPC lifecycle.",
            "Explain why the retry is safe.",
            "Why is the retry safe?",
            "Дай определение моста.",
            "Опиши жизненный цикл RPC.",
            "Ответь полным предложением.",
            "Describe it in one word, then explain why.",
            "Use at most one word for the label, then explain your choice.",
            "Опиши одним словом, затем объясни почему.",
        ):
            self.assertTrue(bridge.requires_multiword_answer(prompt), prompt)
        for prompt in (
            "Name the capital of France.",
            "Reply with one word.",
            "Define the result in one word.",
            "Describe a bridge using one word.",
            "Summarize the result in just one word.",
            "Define it: one word only.",
            "Explain in one word.",
            "Explain why using just one word.",
            "Describe the status; do not answer with more than one word.",
            "Summarize the result. Do not use more than one word.",
            "Return at most one word.",
            "Do not describe it; name the category.",
            "Choose A or B.",
            "Назови столицу Франции.",
            "Ответь да или нет.",
            "Сформулируй ровно одним словом.",
            "Опиши мост в одном слове.",
            "Объясни одним словом.",
            "Опиши статус; не отвечай больше чем одним словом.",
            "Верни максимум одно слово.",
            "Не описывай; назови категорию.",
            "Is this a complete sentence? Answer yes or no.",
            "Does this define a valid bridge? Reply yes or no.",
            "Run the analyze command and reply OK.",
            "Does README contain the word describe? Answer yes or no.",
            "Find the string a sentence and reply FOUND.",
            "Does README contain the word explain?",
            "Есть ли в README слово объясни?",
        ):
            self.assertFalse(bridge.requires_multiword_answer(prompt), prompt)
        self.assertTrue(
            bridge.requires_multiword_answer(
                "Do not answer in one word; explain the bridge."
            )
        )

    def test_required_prose_accepts_substantive_unsegmented_script_sentences(self) -> None:
        for answer in (
            "桥是一种跨越障碍连接两地的结构。",
            "橋は障害物を越えて二つの場所を結ぶ構造です。",
            "这是桥。",
            "橋です。",
        ):
            message = {
                "role": "assistant",
                "content": [{"type": "text", "text": answer}],
                "stopReason": "stop",
                "usage": {"output": 12},
            }
            self.assertIsNone(
                bridge.incomplete_answer_reason(message, answer, False, True),
                answer,
            )
        fragment = {
            "role": "assistant",
            "content": [{"type": "text", "text": "桥梁"}],
            "stopReason": "stop",
            "usage": {"output": 2},
        }
        self.assertEqual(
            "short_required_answer",
            bridge.incomplete_answer_reason(fragment, "桥梁", False, True),
        )

    def _tarkh_model(self):
        model = tiny_model(b"native")
        model.update(id="qwen4-tarkh", status="CANDIDATE")
        model["runtime"].update(serverFlavor="tarkh", minimumLlamaCppVersion="tarkh-2.4.2",
                                recommendedContext=16384, maximumTestedContext=65536, requiresJinja=False)
        model["agent"]["maxTokens"] = 768
        model["artifact"] = dict(file="Qwen4-35B-A3B-Tarkh-v2-M.tarkh", bytes=8544550912,
                                 sha256="40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993")
        install_catalog(model)
        return model

    def test_tarkh_pinned_artifact_is_native_only(self):
        model = self._tarkh_model()
        self.assertEqual(model_store.model_by_id(model["id"]), model)
        self.assertFalse(model_store.slot_snapshots(model))
        self.assertFalse(model_store.adaptive_reasoning_budget_enabled(model))
        self.assertFalse(model_store.adaptive_thinking_enabled(model))
        for section, field, value in [
            ("runtime", "serverFlavor", "stock"), ("runtime", "requiresJinja", True),
            ("runtime", "recommendedContext", 6144), ("runtime", "maximumTestedContext", 12288),
            ("runtime", "maximumTestedContext", 65536.0), ("runtime", "maximumTestedContext", 32768),
            ("runtime", "minimumLlamaCppVersion", "tarkh-2.3.0"),
            ("runtime", "minimumLlamaCppVersion", "b13159"), ("runtime", "serverArgs", ["--jinja"]),
            ("artifact", "file", "other.tarkh"), ("artifact", "sha256", "a" * 64),
            ("artifact", "bytes", 1),
        ]:
            with self.subTest(field=field):
                changed = json.loads(json.dumps(model))
                changed[section][field] = value
                with self.assertRaises(common.PiDeckError):
                    model_store.validate_model(changed)
        fake = tiny_model(b"GGUF")
        fake["artifact"]["file"] = model["artifact"]["file"]
        with self.assertRaises(common.PiDeckError):
            model_store.validate_model(fake)
        with self.assertRaises(common.PiDeckError) as exc:
            server_supervisor.effective_server_arguments(model, Path("/private/model"), 5, 8080, "A"*43)
        self.assertEqual(exc.exception.code, "NATIVE_RUNTIME_REQUIRED")
        with mock.patch.object(server_supervisor, "verify_private") as verify:
            with self.assertRaises(common.PiDeckError) as exc:
                server_supervisor.start_server(dict(operationId=operation_id(), modelId=model["id"]))
            self.assertEqual(exc.exception.code, "NATIVE_RUNTIME_REQUIRED")
            verify.assert_not_called()

    def test_tarkh_default_and_explicit_windows(self):
        catalog = json.loads((RUNTIME_ROOT.parent / "models-v2.json").read_text())
        common.atomic_write_json(model_store.CATALOG_PATH, catalog)
        for entry in catalog["models"]:
            model_id = entry["id"]
            request = {"modelId": model_id}
            with self.subTest(model=model_id):
                self.assertEqual(model_store.model_by_id(model_id, request), entry)
                if model_id != "qwen4-tarkh":
                    self.assertIsNone(model_store.tarkh_context(request))
                    with self.assertRaises(common.PiDeckError):
                        model_store.model_by_id(model_id, dict(request, tarkhContext=16384))
                    continue
                self.assertEqual(model_store.tarkh_context(request), 16384)
                self.assertEqual(entry["runtime"]["recommendedContext"], 16384)
                self.assertEqual(entry["runtime"]["maximumTestedContext"], 65536)
                for size in (4096, 8192, 12288, 16384, 32768, 65536):
                    selected = model_store.model_by_id(model_id, dict(request, tarkhContext=size))
                    self.assertEqual(selected["runtime"]["recommendedContext"], size)
                    self.assertEqual(model_store.pi_advertised_context_window(selected), size + 4096)
                    settings = model_store.ensure_pi_compaction_settings(selected)
                    self.assertEqual(size - 768, size + 4096 - settings["reserveTokens"])
                self.assertEqual(model_store.model_by_id(model_id), entry)
        stale = self._tarkh_model()
        stale["runtime"]["recommendedContext"] = 8192
        install_catalog(stale)
        with self.assertRaises(common.PiDeckError) as failure:
            model_store.model_by_id(stale["id"])
        self.assertEqual(failure.exception.code, "INVALID_CATALOG")

    def test_tarkh_prefill_respects_physical_window(self):
        value = fake_bridge()
        value.config["modelId"] = "qwen4-tarkh"
        op = value.active_operation_id = operation_id()
        for size in (4096, 8192, 12288, 16384, 32768, 65536):
            value.context_window = size
            value._mark_operation(op)
            cursor = value.journal.sequence
            for attempt, processed, total in [(1, size, size), (2, size + 1, size + 1),
                                               (3, size, size + 4096)]:
                value._handle_extension_ui({
                    "method": "setStatus", "statusKey": "pideck-prefill",
                    "statusText": json.dumps(dict(operationId=op, attempt=attempt,
                                                  processed=processed, total=total)),
                })
            _, events = value.journal.after(cursor, 0)
            self.assertEqual([e["payload"]["prefill"] for e in events],
                             [dict(processed=size, total=size)])

    def test_tarkh_authenticated_adoption(self):
        m = self._tarkh_model()
        req = dict(operationId=operation_id(), modelId=m["id"], modelSha256=m["artifact"]["sha256"],
                   owner="android-native", runtimeBuild="tarkh-2.4.2", port=8080, apiKey="A"*43, pid=4242,
                   decodeThreads=5, batchThreads=8, decodeCpuSet="3-7", batchCpuSet="0-7")
        for field, value in (("owner", "termux"), ("runtimeBuild", "b13159"), ("port", 1234),
                             ("modelSha256", "b"*64), ("apiKey", "short")):
            with self.subTest(field=field), mock.patch.object(server_supervisor, "strict_health") as probe:
                with self.assertRaises(common.PiDeckError):
                    server_supervisor.adopt_external_server({**req, field: value})
                probe.assert_not_called()

        def reply(code, payload):
            return mock.Mock(status=code, read=mock.Mock(return_value=json.dumps(payload).encode()))

        for ctx in (None, False, "16384", 16384.0, 4096, 8192, 12288, 32768):
            with self.subTest(max_ctx=ctx), mock.patch.object(server_supervisor.http.client, "HTTPConnection") as conn:
                conn.return_value.getresponse.side_effect = [
                    reply(200, {"status": "ok", "engine_version": "2.4.2", "max_ctx": ctx, "kv_max": ctx})
                ]
                with self.assertRaises(common.PiDeckError):
                    server_supervisor.adopt_external_server(req)
                self.assertFalse(server_supervisor.PI_MODELS.exists())
        for kv in (None, "65536", 65536.0, 16384, 32768, 65535):
            with self.subTest(kv_max=kv), mock.patch.object(server_supervisor.http.client, "HTTPConnection") as conn:
                conn.return_value.getresponse.return_value = reply(200, {
                    "status": "ok", "engine_version": "2.4.2", "max_ctx": 65536, "kv_max": kv})
                with self.assertRaises(common.PiDeckError) as error:
                    server_supervisor.adopt_external_server(dict(req, tarkhContext=65536))
                self.assertEqual(error.exception.code, "HEALTH_NOT_READY")
                self.assertFalse(server_supervisor.PI_MODELS.exists())
        for health, version, challenge, answer, alias in [
            ("loading", "2.4.2", 401, 200, m["id"]), ("ok", "2.3.0", 401, 200, m["id"]),
            ("ok", "2.4.2", 200, 200, m["id"]), ("ok", "2.4.2", 401, 302, m["id"]),
            ("ok", "2.4.2", 401, 401, m["id"]), ("ok", "2.4.2", 401, 200, "wrong"),
        ]:
            with self.subTest(case=(health, version, challenge, answer, alias)), mock.patch.object(
                server_supervisor.http.client, "HTTPConnection"
            ) as conn:
                conn.return_value.getresponse.side_effect = [
                    reply(200, {"status": health, "engine_version": version, "max_ctx": 16384, "kv_max": 16384}),
                    reply(challenge, {}), reply(answer, {"data": [{"id": alias}]})
                ]
                with self.assertRaises(common.PiDeckError):
                    server_supervisor.adopt_external_server(req)
                self.assertFalse(server_supervisor.SERVER_API_KEY.exists())
                self.assertFalse(server_supervisor.PI_MODELS.exists())

        with mock.patch.object(server_supervisor.http.client, "HTTPConnection") as conn, \
             mock.patch.object(server_supervisor, "_wake_lock"):
            conn.return_value.getresponse.side_effect = [
                reply(200, {"status": "ok", "engine_version": "2.4.2", "max_ctx": 16384, "kv_max": 16384}),
                reply(401, {}), reply(200, {"data": [{"id": m["id"]}]})
            ]
            result = server_supervisor.adopt_external_server(req)
            self.assertEqual(result["state"], "READY")
            self.assertEqual(result["tarkhContext"], 16384)
            self.assertNotIn(req["apiKey"], json.dumps(result))
            self.assertEqual(conn.return_value.request.call_args_list, [
                mock.call("GET", "/health", headers={}), mock.call("GET", "/v1/models", headers={}),
                mock.call("GET", "/v1/models", headers={"Authorization": "Bearer " + req["apiKey"]}),
            ])
            profile = common.read_json(server_supervisor.PI_MODELS)["providers"]["pideck"]
            self.assertEqual(profile["baseUrl"], "http://127.0.0.1:8080/v1")
            self.assertEqual(profile["models"][0]["contextWindow"], 20480)
            self.assertFalse(profile["models"][0]["reasoning"])
            self.assertNotIn("thinkingFormat", profile["compat"])
            status = common.read_json(server_supervisor.SERVER_STATUS)
            self.assertNotIn(req["apiKey"], json.dumps(status))
            common.atomic_write_json(server_supervisor.SERVER_STATUS, {**status, "runtimeBuild": "b13159"})
            self.assertEqual(server_supervisor.read_server_status()["state"], "CRASHED")

    def test_tarkh_window_is_request_local_and_checked_against_native_health(self):
        m = self._tarkh_model()
        req = dict(operationId=operation_id(), modelId=m["id"], modelSha256=m["artifact"]["sha256"],
                   owner="android-native", runtimeBuild="tarkh-2.4.2", port=8080, apiKey="A"*43, pid=4242,
                   decodeThreads=5, batchThreads=8, decodeCpuSet="3-7", batchCpuSet="0-7")
        with mock.patch.object(server_supervisor, "strict_health") as health:
            for bad in [None, True, 4095, 4097, "4096", 8192.0, "16384", 16384.0, 16385, 32767, 32769, 65535, 65537, 131072, "65536", 65536.0, [8192]]:
                with self.subTest(value=bad), self.assertRaises(common.PiDeckError):
                    server_supervisor.adopt_external_server(dict(req, tarkhContext=bad))
            with self.assertRaises(common.PiDeckError):
                server_supervisor.adopt_external_server(req, dict(req, tarkhContext=4096))
            health.assert_not_called()
        for size in (4096, 8192, 12288, 16384, 32768, 65536):
            profile = dict(req, tarkhContext=size)
            model = model_store.model_by_id(m["id"], profile)
            settings = model_store.ensure_pi_compaction_settings(model)
            self.assertEqual(settings["keepRecentTokens"], min(3072, size // 4))
            self.assertEqual(settings["reserveTokens"], 4096 + 768)
            reply = lambda code, data: mock.Mock(status=code, read=mock.Mock(return_value=json.dumps(data).encode()))
            with mock.patch.object(server_supervisor.http.client, "HTTPConnection") as conn, mock.patch.object(server_supervisor, "_wake_lock"):
                conn.return_value.getresponse.side_effect = [
                    reply(200, {"status": "ok", "engine_version": "2.4.2", "max_ctx": size, "kv_max": size}),
                    reply(401, {}), reply(200, {"data": [{"id": m["id"]}]}),
                    reply(200, {"status": "ok", "engine_version": "2.4.2", "max_ctx": 4096 if size!=4096 else 8192, "kv_max": 4096 if size!=4096 else 8192}),
                ]
                server_supervisor.adopt_external_server(profile, profile)
                self.assertEqual(server_supervisor.read_server_status()["state"], "CRASHED")
            desc = common.read_json(server_supervisor.PI_MODELS)["providers"]["pideck"]["models"][0]
            self.assertEqual(desc["contextWindow"], size + 4096)
            self.assertEqual(common.read_json(server_supervisor.SERVER_STATUS)["tarkhContext"], size)
            self.assertEqual(model_store.model_by_id(m["id"]), m)
        other = tiny_model(b"foo")
        install_catalog(other)
        with self.assertRaises(common.PiDeckError):
            model_store.model_by_id(other["id"], dict(modelId=other["id"], tarkhContext=4096))

    def test_tarkh_legacy_or_stale_window_requires_readoption(self):
        m = self._tarkh_model()
        legacy = dict(modelId=m["id"], state="READY", owner="android-native", modelSha256=m["artifact"]["sha256"],
                      runtimeBuild="tarkh-2.4.2", port=8080)
        common.atomic_write_json(server_supervisor.SERVER_STATUS, legacy)
        with mock.patch.object(server_supervisor, "strict_health") as health:
            self.assertEqual(server_supervisor.read_server_status()["state"], "CRASHED")
            health.assert_not_called()
        server_supervisor._write_pi_models("A"*43, 8080, m)
        with self.assertRaises(common.PiDeckError) as failure:
            launcher.agent_once(dict(modelId=m["id"], agentMode="agent", accessProfile="read_only",
                               operationId=operation_id(), prompt="read fixture", tarkhContext=4096))
        self.assertEqual(failure.exception.code, "INVALID_CONTEXT")

    def test_tarkh_reconfigure_validates_context_and_restores_usage(self):
        m = self._tarkh_model()
        value = fake_bridge()
        request = dict(schemaVersion=1, modelId=m["id"], operationId=operation_id(),
                       accessProfile="read_only", sessionId=value.session_id, tarkhContext=12288)
        common.atomic_write_bytes(server_supervisor.SERVER_API_KEY, b"A"*43, 0o600)
        common.atomic_write_json(bridge.SESSION_CHECKPOINT, dict(schemaVersion=1,
            sessionId=value.session_id, sessionStats=dict(contextUsage=dict(tokens=3072, contextWindow=4096))))
        server = dict(modelId=m["id"], state="READY", modelSha256=m["artifact"]["sha256"], port=8080, tarkhContext=4096)
        with mock.patch.object(bridge, "read_server_status", return_value=server), \
             mock.patch.object(bridge, "strict_health"), mock.patch.object(bridge.PiRpcChild, "start"):
            with self.assertRaises(common.PiDeckError):
                value.reconfigure(request)
            self.assertFalse(value.child.stopped)
            server["tarkhContext"] = 12288
            self.assertEqual(value.reconfigure(request)["tarkhContext"], 12288)
            self.assertEqual(value.config["tarkhContext"], 12288)
            self.assertEqual(value.context_window, 12288)
            self.assertEqual(value.session_stats["contextUsage"]["percent"], 25)
            self.assertEqual(common.read_json(bridge.BRIDGE_CONFIG)["tarkhContext"], 12288)
            self.assertEqual(value.state()["tarkhContext"], 12288)
            other = tiny_model(b"other")
            install_catalog(other)
            server.pop("tarkhContext")
            server.update(modelId=other["id"], modelSha256=other["artifact"]["sha256"])
            request.pop("tarkhContext")
            request.update(modelId=other["id"], operationId=operation_id())
            self.assertNotIn("tarkhContext", value.reconfigure(request))
            self.assertNotIn("tarkhContext", value.state())
            self.assertNotIn("tarkhContext", common.read_json(bridge.BRIDGE_CONFIG))
            self.assertEqual(value.context_window, other["runtime"]["recommendedContext"])

    def test_tarkh_pi_omits_llama_cache_in_rpc_and_once(self):
        m = self._tarkh_model()
        for path in RUNTIME_ROOT.glob("pideck-*"):
            if path.name != "pideck-local-cache.ts":
                shutil.copyfile(path, common.BASE / "runtime" / path.name)
        request = dict(modelId=m["id"], agentMode="agent", accessProfile="read_only", operationId=operation_id(),
                       bootstrapOperationId=operation_id(), prompt="read fixture")
        for size in (16384, 4096, 8192, 12288, 32768, 65536):
            if size != 16384:
                request["tarkhContext"] = size
            for launch in (bridge.PiRpcChild(mock.Mock(config=request)).start, lambda: launcher.agent_once(request)):
                with mock.patch.object(subprocess, "Popen", side_effect=InterruptedError) as popen:
                    with self.assertRaises(InterruptedError):
                        launch()
                    self.assertNotIn(str(bridge.LOCAL_CACHE_EXTENSION), popen.call_args.args[0])
                    self.assertIn("--no-mcp", popen.call_args.args[0])
                    env = popen.call_args.kwargs["env"]
                    for key in ("SLOT_SNAPSHOTS", "CROSS_SESSION_PREFIX", "ADAPTIVE_THINKING",
                                "ADAPTIVE_REASONING_BUDGET", "STABLE_TOOL_CHOICE_PREFIX"):
                        self.assertEqual(env["PIDECK_" + key], "0")
                    self.assertEqual(env["PIDECK_REAL_CONTEXT_WINDOW"], str(size))

    def test_external_server_adoption_is_health_bound_and_exact(self) -> None:
        model = tiny_model(b"GGUF")
        install_catalog(model)
        request = {
            "schemaVersion": 1,
            "operationId": operation_id(),
            "modelId": model["id"],
            "modelSha256": model["artifact"]["sha256"],
            "owner": "android-native",
            "runtimeBuild": "b13159",
            "port": 8080,
            "apiKey": "A" * 43,
            "pid": 4242,
            "decodeThreads": 5,
            "batchThreads": 8,
            "decodeCpuSet": "3-7",
            "batchCpuSet": "0-7",
        }
        with (
            mock.patch.object(
                server_supervisor, "strict_health", return_value={"status": "ok"}
            ) as health,
            mock.patch.object(server_supervisor, "_write_pi_models") as write_models,
            mock.patch.object(server_supervisor, "_wake_lock") as wake_lock,
        ):
            result = server_supervisor.adopt_external_server(request)
            status = server_supervisor.read_server_status()
        self.assertEqual("READY", result["state"])
        self.assertEqual("android-native", status["owner"])
        self.assertEqual("3-7", status["decodeCpuSet"])
        self.assertEqual("0-7", status["batchCpuSet"])
        health.assert_called()
        write_models.assert_called_once_with("A" * 43, 8080, model)
        wake_lock.assert_called_once_with(False)
        self.assertEqual(
            ("A" * 43).encode("ascii"),
            server_supervisor.SERVER_API_KEY.read_bytes(),
        )

    def test_fork_adoption_requires_its_pinned_sidecar(self) -> None:
        for flavor, runtime_build in (("nanbeige42", "nanbeige42-c6640a1"),
                                      ("prism", "prism-842b188")):
            with self.subTest(flavor=flavor):
                model = tiny_model(b"GGUF")
                model["runtime"]["serverFlavor"] = flavor
                model["runtime"]["minimumLlamaCppVersion"] = runtime_build
                install_catalog(model)
                request = {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "modelId": model["id"],
                    "modelSha256": model["artifact"]["sha256"],
                    "owner": "android-native",
                    "runtimeBuild": runtime_build,
                    "port": 8080,
                    "apiKey": "A" * 43,
                    "pid": 4242,
                    "decodeThreads": 5,
                    "batchThreads": 8,
                    "decodeCpuSet": "3-7",
                    "batchCpuSet": "0-7",
                }
                with (
                    mock.patch.object(server_supervisor, "strict_health"),
                    mock.patch.object(server_supervisor, "_write_pi_models"),
                    mock.patch.object(server_supervisor, "_wake_lock"),
                ):
                    result = server_supervisor.adopt_external_server(request)
                self.assertEqual("READY", result["state"])
                self.assertEqual(
                    runtime_build,
                    server_supervisor.read_server_status()["runtimeBuild"],
                )

                request["operationId"] = operation_id()
                request["runtimeBuild"] = "b13159"
                with self.assertRaises(common.PiDeckError) as raised:
                    server_supervisor.adopt_external_server(request)
                self.assertEqual("WRONG_RUNTIME", raised.exception.code)

    def test_k2_adoption_requires_its_pinned_sidecar(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["serverFlavor"] = "k2horizon"
        model["runtime"]["minimumLlamaCppVersion"] = "k2horizon-35999d1-p2"
        install_catalog(model)
        request = {
            "schemaVersion": 1,
            "operationId": operation_id(),
            "modelId": model["id"],
            "modelSha256": model["artifact"]["sha256"],
            "owner": "android-native",
            "runtimeBuild": "k2horizon-35999d1-p2",
            "port": 8080,
            "apiKey": "A" * 43,
            "pid": 4242,
            "decodeThreads": 5,
            "batchThreads": 8,
            "decodeCpuSet": "3-7",
            "batchCpuSet": "0-7",
        }
        with (
            mock.patch.object(server_supervisor, "strict_health"),
            mock.patch.object(server_supervisor, "_write_pi_models"),
            mock.patch.object(server_supervisor, "_wake_lock"),
        ):
            result = server_supervisor.adopt_external_server(request)
        self.assertEqual("READY", result["state"])
        self.assertEqual(
            "k2horizon-35999d1-p2",
            server_supervisor.read_server_status()["runtimeBuild"],
        )

        request["operationId"] = operation_id()
        request["runtimeBuild"] = "b13159"
        with self.assertRaises(common.PiDeckError) as raised:
            server_supervisor.adopt_external_server(request)
        self.assertEqual("WRONG_RUNTIME", raised.exception.code)

    def test_pi_model_config_offsets_fixed_api_margin_without_growing_llama_context(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["recommendedContext"] = 10_240
        model["agent"]["maxTokens"] = 1_536
        install_catalog(model)

        server_supervisor._write_pi_models("A" * 43, 8080, model)

        config = json.loads(server_supervisor.PI_MODELS.read_text("utf-8"))
        provider = config["providers"]["pideck"]
        self.assertEqual("openai-completions", provider["api"])
        self.assertTrue(provider["compat"]["supportsUsageInStreaming"])
        self.assertFalse(provider["compat"]["supportsStrictMode"])
        self.assertFalse(provider["compat"]["supportsOpenAIGrammarTools"])
        self.assertNotIn("thinkingFormat", provider["compat"])
        self.assertEqual([model["id"]], [entry["id"] for entry in provider["models"]])
        self.assertEqual(14_336, provider["models"][0]["contextWindow"])
        self.assertEqual(1_536, provider["models"][0]["maxTokens"])

        arguments = server_supervisor.effective_server_arguments(
            model, Path("/private/model.gguf"), 8, 8080, "A" * 43
        )
        self.assertEqual("10240", arguments[arguments.index("-c") + 1])

    def test_qwen_thinking_switch_is_not_applied_to_other_reasoning_models(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["reasoningMode"] = "on"
        model["source"]["architecture"] = "qwen3.5"
        server_supervisor._write_pi_models("A" * 43, 8080, model)
        provider = json.loads(server_supervisor.PI_MODELS.read_text("utf-8"))["providers"]["pideck"]
        self.assertTrue(provider["models"][0]["reasoning"])
        self.assertEqual("qwen-chat-template", provider["compat"]["thinkingFormat"])
        self.assertTrue(model_store.adaptive_thinking_enabled(model))

        model["source"]["architecture"] = "lfm2"
        server_supervisor._write_pi_models("A" * 43, 8080, model)
        provider = json.loads(server_supervisor.PI_MODELS.read_text("utf-8"))["providers"]["pideck"]
        self.assertTrue(provider["models"][0]["reasoning"])
        self.assertNotIn("thinkingFormat", provider["compat"])
        self.assertFalse(model_store.adaptive_thinking_enabled(model))

    def test_compact_bonsai_profiles_keep_prism_and_text_only_pi_contract(self) -> None:
        catalog = json.loads((REPOSITORY / "tests/fixtures/models-v2-legacy.json").read_text())
        for model_id in ("bonsai2-4b", "bonsai2-9b"):
            with self.subTest(model=model_id):
                model = next(entry for entry in catalog["models"] if entry["id"] == model_id)
                model_store.validate_model(model)
                install_catalog(model)
                self.assertEqual(model, model_store.model_by_id(model_id))
                self.assertEqual("prism-842b188", model["runtime"]["minimumLlamaCppVersion"])
                # A Termux stock-server launch must fail closed for these quantizations;
                # Android starts Prism and the bridge adopts that exact runtime instead.
                with self.assertRaises(common.PiDeckError) as raised:
                    server_supervisor.effective_server_arguments(
                        model, Path("/private/model.gguf"), 4, 8080, "A" * 43)
                self.assertEqual("NATIVE_RUNTIME_REQUIRED", raised.exception.code)
                server_supervisor._write_pi_models("A" * 43, 8080, model)
                provider = json.loads(server_supervisor.PI_MODELS.read_text())["providers"]["pideck"]
                self.assertEqual([model_id], [entry["id"] for entry in provider["models"]])
                self.assertEqual(["text"], provider["models"][0]["input"])
                self.assertFalse(provider["models"][0]["reasoning"])
                self.assertEqual(8192, provider["models"][0]["contextWindow"])
                self.assertEqual(1024, provider["models"][0]["maxTokens"])
                self.assertFalse(provider["compat"]["supportsStrictMode"])
                self.assertNotIn("thinkingFormat", provider["compat"])

    def test_terminal_prefix_reuse_requires_the_measured_artifact_and_runtime(self) -> None:
        catalog = json.loads((Path(__file__).resolve().parents[2]
                              / "app/src/main/assets/models-v2.json").read_text("utf-8"))
        expected = {
            "qwen3.5-0.8b",
            "lfm3-1.7b-qad",
            "lfm2.5-2.6b-qad",
            "minicpm5-2b",
            "nanbeige4.3-3b",
            "qwen3.5-4b-q4_0",
            "k2-horizon-3.7b",
            "qwen3.8-4b-distill",
            "bonsai2-4b",
            "bonsai2-9b",
        }
        for entry in catalog["models"]:
            with self.subTest(model=entry["id"]):
                self.assertEqual(entry["id"] in expected,
                                 model_store.stable_tool_choice_prefix(entry))
                if entry["id"] not in expected:
                    continue
                for section, field in (("artifact", "sha256"),
                                       ("runtime", "serverFlavor"),
                                       ("runtime", "minimumLlamaCppVersion")):
                    changed = json.loads(json.dumps(entry))
                    changed[section][field] = "unmeasured"
                    self.assertFalse(model_store.stable_tool_choice_prefix(changed))
        self.assertFalse(model_store.stable_tool_choice_prefix({}))

    def test_cross_session_prefix_is_limited_to_the_checkpointing_runtime(self) -> None:
        catalog = json.loads((Path(__file__).resolve().parents[2]
                              / "app/src/main/assets/models-v2.json").read_text("utf-8"))
        for entry in catalog["models"]:
            with self.subTest(model=entry["id"]):
                runtime = entry["runtime"]
                self.assertEqual(
                    (runtime["serverFlavor"], runtime["minimumLlamaCppVersion"])
                    == ("stock", "b13159"),
                    model_store.cross_session_prefix(entry),
                )
        stock = tiny_model(b"GGUF")
        self.assertTrue(model_store.cross_session_prefix(stock))
        stock["runtime"]["minimumLlamaCppVersion"] = "b10333"
        self.assertFalse(model_store.cross_session_prefix(stock))
        self.assertFalse(model_store.cross_session_prefix({}))
        self.assertFalse(model_store.cross_session_prefix({"runtime": "stock"}))

    def test_bonsai_saved_prefix_requires_the_verified_artifact_runtime_and_context(self) -> None:
        catalog = json.loads((Path(__file__).resolve().parents[2]
                              / "app/src/main/assets/models-v2.json").read_text("utf-8"))
        for entry in catalog["models"]:
            with self.subTest(model=entry["id"]):
                bonsai = entry["id"] in {"bonsai2-4b", "bonsai2-9b"}
                self.assertEqual(model_store.cross_session_prefix(entry) or bonsai,
                                 model_store.slot_snapshots(entry))
                if not bonsai:
                    continue
                self.assertFalse(model_store.cross_session_prefix(entry),
                                 "saved slots must not enable unverified live checkpoints")
                for section, field, value in (("artifact", "sha256", "f" * 64),
                                              ("runtime", "serverFlavor", "unknown"),
                                              ("runtime", "minimumLlamaCppVersion", "unknown"),
                                              ("runtime", "recommendedContext", 8192)):
                    changed = json.loads(json.dumps(entry))
                    changed[section][field] = value
                    self.assertFalse(model_store.slot_snapshots(changed))
                changed = json.loads(json.dumps(entry))
                changed["id"] = "unverified-bonsai"
                self.assertFalse(model_store.slot_snapshots(changed))
        for malformed in ({}, {"runtime": "prism"}, {"id": [], "runtime": {}}, None):
            self.assertFalse(model_store.slot_snapshots(malformed))

    def test_idempotent_server_start_refreshes_stale_pi_model_contract(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["recommendedContext"] = 4_096
        model["agent"]["maxTokens"] = 1_024
        install_catalog(model)
        common.atomic_write_json(
            server_supervisor.SERVER_METADATA,
            {
                "port": 8080,
                "modelSha256": model["artifact"]["sha256"],
            },
        )
        common.atomic_write_json(
            server_supervisor.SERVER_STATUS,
            {"state": "READY", "modelId": model["id"]},
        )
        common.atomic_write_bytes(
            server_supervisor.SERVER_API_KEY, b"A" * 43, 0o600
        )
        common.atomic_write_json(
            server_supervisor.PI_MODELS,
            {"providers": {"pideck": {"models": [{"contextWindow": 4_096}]}}},
        )

        with (
            mock.patch.object(
                server_supervisor,
                "verify_private",
                return_value={"state": "READY"},
            ),
            mock.patch.object(server_supervisor, "process_alive", return_value=True),
            mock.patch.object(server_supervisor, "strict_health") as health,
            mock.patch.object(server_supervisor, "terminate_exact") as terminate,
            mock.patch.object(server_supervisor.subprocess, "Popen") as popen,
        ):
            result = server_supervisor.start_server(
                {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "modelId": model["id"],
                    "port": 8080,
                }
            )

        self.assertTrue(result["idempotent"])
        health.assert_called_once_with(8080, model["id"], "A" * 43)
        terminate.assert_not_called()
        popen.assert_not_called()
        refreshed = json.loads(server_supervisor.PI_MODELS.read_text("utf-8"))
        descriptor = refreshed["providers"]["pideck"]["models"][0]
        self.assertEqual(8_192, descriptor["contextWindow"])
        self.assertEqual(1_024, descriptor["maxTokens"])

    def test_external_server_adoption_rejects_claim_without_health(self) -> None:
        model = tiny_model(b"GGUF")
        install_catalog(model)
        request = {
            "schemaVersion": 1,
            "operationId": operation_id(),
            "modelId": model["id"],
            "modelSha256": model["artifact"]["sha256"],
            "owner": "android-native",
            "runtimeBuild": "b13159",
            "port": 8080,
            "apiKey": "A" * 43,
            "decodeThreads": 5,
            "batchThreads": 8,
            "decodeCpuSet": "3-7",
            "batchCpuSet": "0-7",
        }
        with mock.patch.object(
            server_supervisor,
            "strict_health",
            side_effect=common.PiDeckError("HEALTH_UNREACHABLE", "down"),
        ):
            with self.assertRaises(common.PiDeckError) as raised:
                server_supervisor.adopt_external_server(request)
        self.assertEqual("HEALTH_UNREACHABLE", raised.exception.code)
        self.assertFalse(server_supervisor.SERVER_STATUS.exists())

    def test_legacy_server_takeover_matches_only_exact_01x_command(self) -> None:
        model = tiny_model(b"GGUF")
        install_catalog(model)
        arguments = [
            "llama-server",
            "-m",
            str(
                common.BASE.parent
                / "storage"
                / "downloads"
                / "PiDeck"
                / "models"
                / model["artifact"]["file"]
            ),
            "--alias",
            model["id"],
            "--host",
            "127.0.0.1",
            "--port",
            "8080",
            "-c",
            "8192",
            "-np",
            "1",
            "-t",
            "7",
            "--jinja",
            "--reasoning",
            "off",
            "--temp",
            "0.7",
            "--top-p",
            "0.8",
            "--top-k",
            "20",
            "--min-p",
            "0.0",
            "--presence-penalty",
            "1.5",
        ]
        self.assertTrue(
            server_supervisor._legacy_arguments_recognized(arguments, 8080)
        )
        for index, replacement in (
            (6, "0.0.0.0"),
            (8, "8081"),
            (2, "/tmp/unmanaged.gguf"),
        ):
            changed = list(arguments)
            changed[index] = replacement
            self.assertFalse(
                server_supervisor._legacy_arguments_recognized(changed, 8080)
            )
        self.assertFalse(
            server_supervisor._legacy_arguments_recognized(arguments, 8081)
        )
        self.assertFalse(
            server_supervisor._legacy_arguments_recognized(
                [*arguments, "--api-key", "unmanaged"], 8080
            )
        )

    def test_legacy_server_takeover_rechecks_before_signalling(self) -> None:
        candidate = {
            "pid": 4242,
            "procStartTicks": 123,
            "arguments": ["llama-server"],
        }
        legacy_pid = common.BASE / "legacy-server.pid"
        legacy_pid.write_text("4242\n", encoding="ascii")
        with (
            mock.patch.object(
                server_supervisor, "_legacy_candidate", return_value=candidate
            ),
            mock.patch.object(
                server_supervisor, "_legacy_candidate_matches", return_value=False
            ),
            mock.patch.object(
                server_supervisor, "LEGACY_SERVER_PID", legacy_pid
            ),
            mock.patch.object(server_supervisor, "_wake_lock") as wake_lock,
            mock.patch.object(server_supervisor.os, "kill") as kill,
        ):
            self.assertTrue(server_supervisor._retire_legacy_server(8080))
        kill.assert_not_called()
        self.assertFalse(legacy_pid.exists())
        wake_lock.assert_called_once_with(False)

    def test_legacy_pidfile_is_bound_to_process_start_time(self) -> None:
        with (
            mock.patch.object(
                server_supervisor.os, "sysconf", return_value=100
            ),
            mock.patch.object(server_supervisor.time, "time", return_value=10_000.0),
            mock.patch.object(
                server_supervisor.time, "clock_gettime", return_value=2_000.0
            ),
        ):
            self.assertTrue(
                server_supervisor._process_started_before_file(100_000, 9_000.1)
            )
            self.assertFalse(
                server_supervisor._process_started_before_file(100_000, 8_990.0)
            )

    def test_supervisor_failed_start_cleans_wake_lock_and_keeps_failed_state(self) -> None:
        model = tiny_model(b"GGUF")
        install_catalog(model)
        config = {
            "schemaVersion": 1,
            "operationId": operation_id(),
            "modelId": model["id"],
            "threads": 4,
            "port": 8080,
        }
        config_path = common.BASE / "server" / "fixture-launch.json"
        common.atomic_write_json(config_path, config)
        common.atomic_write_bytes(server_supervisor.SERVER_API_KEY, b"secret")

        class ExitedChild:
            pid = 4242
            returncode = 17
            stdout = io.BytesIO()

            def poll(self) -> int:
                return 17

            def kill(self) -> None:
                raise AssertionError("An exited child must not be killed")

        wake_calls: list[bool] = []
        with (
            mock.patch.object(server_supervisor, "model_by_id", return_value=model),
            mock.patch.object(
                server_supervisor,
                "verify_private",
                return_value={"state": "READY"},
            ),
            mock.patch.object(
                server_supervisor,
                "effective_server_arguments",
                return_value=["llama-server"],
            ),
            mock.patch.object(
                server_supervisor.subprocess,
                "Popen",
                return_value=ExitedChild(),
            ),
            mock.patch.object(
                server_supervisor,
                "metadata_for_process",
                return_value={"pid": 4242},
            ),
            mock.patch.object(
                server_supervisor,
                "_wake_lock",
                side_effect=wake_calls.append,
            ),
            mock.patch.object(server_supervisor.signal, "signal"),
        ):
            self.assertEqual(23, server_supervisor.server_daemon(config_path))
        self.assertEqual([True, False], wake_calls)
        self.assertEqual(
            "FAILED", common.read_json(server_supervisor.SERVER_STATUS)["state"]
        )

    def test_bridge_token_is_exact_canonical_256_bit_base64url(self) -> None:
        valid = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        self.assertEqual(valid.encode("ascii"), bridge.validated_token(valid))
        for invalid in ("short", valid + "A", "é" * 43, "+" + valid[1:]):
            with self.assertRaises(common.PiDeckError):
                bridge.validated_token(invalid)

    def test_system_prompt_is_private_integrity_checked_and_not_metadata(self) -> None:
        marker = "PIDECK_SYSTEM_SECRET_ёж"
        descriptor, content = bridge.parse_system_prompt_request(
            {"systemPromptMode": "append", "systemPrompt": marker}
        )
        self.assertEqual("append", descriptor["systemPromptMode"])
        self.assertEqual(len(marker.encode("utf-8")), descriptor["systemPromptBytes"])
        self.assertNotIn(marker, json.dumps(descriptor))

        bridge.persist_system_prompt(bridge.SYSTEM_PROMPT_FILE, content)
        self.assertEqual(0o600, bridge.SYSTEM_PROMPT_FILE.stat().st_mode & 0o777)
        environment = bridge.system_prompt_environment(descriptor)
        self.assertEqual("append", environment["PIDECK_SYSTEM_PROMPT_MODE"])
        self.assertEqual(
            str(bridge.SYSTEM_PROMPT_FILE),
            environment["PIDECK_SYSTEM_PROMPT_PATH"],
        )
        self.assertNotIn(marker, json.dumps(environment))

        bridge.SYSTEM_PROMPT_FILE.write_text("tampered", encoding="utf-8")
        with self.assertRaises(common.PiDeckError) as raised:
            bridge.system_prompt_environment(descriptor)
        self.assertEqual("SYSTEM_PROMPT_INTEGRITY", raised.exception.code)

    def test_system_prompt_modes_size_limit_and_default_cleanup(self) -> None:
        replacement, content = bridge.parse_system_prompt_request(
            {"systemPromptMode": "replace", "systemPrompt": "only this"}
        )
        bridge.persist_system_prompt(bridge.SYSTEM_PROMPT_FILE, content)
        self.assertEqual(
            "replace",
            bridge.system_prompt_environment(replacement)[
                "PIDECK_SYSTEM_PROMPT_MODE"
            ],
        )

        default, empty = bridge.parse_system_prompt_request(
            {"systemPromptMode": "append", "systemPrompt": ""}
        )
        bridge.persist_system_prompt(bridge.SYSTEM_PROMPT_FILE, empty)
        self.assertEqual("default", default["systemPromptMode"])
        self.assertEqual(bridge.EMPTY_PROMPT_SHA256, default["systemPromptSha256"])
        self.assertFalse(bridge.SYSTEM_PROMPT_FILE.exists())
        self.assertEqual(
            {"PIDECK_SYSTEM_PROMPT_MODE": "default"},
            bridge.system_prompt_environment(default),
        )

        with self.assertRaises(common.PiDeckError) as raised:
            bridge.parse_system_prompt_request(
                {
                    "systemPromptMode": "append",
                    "systemPrompt": "я" * (bridge.MAX_SYSTEM_PROMPT_BYTES // 2 + 1),
                }
            )
        self.assertEqual("SYSTEM_PROMPT_TOO_LARGE", raised.exception.code)
        with self.assertRaises(common.PiDeckError) as raised:
            bridge.parse_system_prompt_request(
                {"systemPromptMode": "unknown", "systemPrompt": "value"}
            )
        self.assertEqual("INVALID_SYSTEM_PROMPT_MODE", raised.exception.code)

    def test_bridge_state_exposes_only_system_prompt_fingerprint(self) -> None:
        value = fake_bridge()
        marker = "PIDECK_STATE_SECRET"
        descriptor, _content = bridge.parse_system_prompt_request(
            {"systemPromptMode": "append", "systemPrompt": marker}
        )
        value.config.update(descriptor)
        state = value.state()
        self.assertEqual("append", state["systemPromptMode"])
        self.assertEqual(descriptor["systemPromptSha256"], state["systemPromptSha256"])
        self.assertEqual(len(marker), state["systemPromptBytes"])
        self.assertNotIn(marker, json.dumps(state))

    def test_runtime_version_gate_is_exact_and_bounded(self) -> None:
        self.assertTrue(launcher._semver_at_least("v22.19.0", "22.19.0"))
        self.assertTrue(launcher._semver_at_least("node v24.4.1", "22.19.0"))
        self.assertFalse(launcher._semver_at_least("v22.18.9", "22.19.0"))
        self.assertFalse(launcher._semver_at_least("unknown", "22.19.0"))
        self.assertTrue(
            launcher._llama_in_range("version: 10092 (fixture)", "b10092", "b10092")
        )
        self.assertFalse(
            launcher._llama_in_range("version: 10093", "b10092", "b10092")
        )
        self.assertIsNone(launcher._llama_build("version: 0 (unknown)"))
        self.assertEqual(
            10092, launcher._llama_build("0.0.0-b10092-0")
        )
        self.assertEqual(
            "0.0.0-b10092-0",
            launcher._resolved_llama_version(
                "version: 0 (unknown)", "0.0.0-b10092-0"
            ),
        )
        self.assertEqual(
            "version: 10093",
            launcher._resolved_llama_version(
                "version: 10093", "0.0.0-b10092-0"
            ),
        )
        self.assertIsNone(
            launcher._resolved_llama_version(None, "0.0.0-b10092-0")
        )

    def test_bridge_bootstrap_rejects_unknown_model_before_process_start(self) -> None:
        install_catalog(tiny_model(b"GGUF"))
        with self.assertRaises(common.PiDeckError) as raised:
            bridge.bootstrap_bridge(
                {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "token": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                    "modelId": "deleted-model",
                    "accessProfile": "read_only",
                    "port": 8787,
                }
            )
        self.assertEqual("UNKNOWN_MODEL", raised.exception.code)

    def test_bridge_idempotence_is_fenced_by_loaded_pi_context_contract(self) -> None:
        token_sha256 = "a" * 64
        compaction = {
            "enabled": True,
            "reserveTokens": 5_120,
            "keepRecentTokens": 1_024,
        }
        system_prompt, _content = bridge.parse_system_prompt_request({})
        existing = {
            "modelId": "fixture-model",
            "accessProfile": "read_only",
            "agentMode": "agent",
            "sessionId": None,
            "port": 8787,
            "tokenSha256": token_sha256,
            "piContextContractVersion": model_store.PI_CONTEXT_CONTRACT_VERSION,
            "compactionSettings": compaction,
            "systemPromptMode": system_prompt["systemPromptMode"],
            "systemPromptSha256": system_prompt["systemPromptSha256"],
            "systemPromptBytes": system_prompt["systemPromptBytes"],
        }

        def matches(candidate: dict) -> bool:
            return bridge._bridge_launch_matches(
                candidate,
                model_id="fixture-model",
                profile="read_only",
                autonomous_until=0,
                agent_mode="agent",
                session_id=None,
                port=8787,
                token_sha256=token_sha256,
                system_prompt=system_prompt,
                compaction=compaction,
            )

        self.assertTrue(matches(existing))
        self.assertFalse(matches(dict(existing, tarkhContext=8192)))
        stale_version = dict(existing)
        stale_version.pop("piContextContractVersion")
        self.assertFalse(matches(stale_version))
        stale_compaction = dict(existing)
        stale_compaction["compactionSettings"] = {
            **compaction,
            "reserveTokens": 2_048,
        }
        self.assertFalse(matches(stale_compaction))

    def test_abort_cancels_an_active_compaction_by_stopping_pi(self) -> None:
        value = fake_bridge()
        target = operation_id()
        value.active_operation_id = target
        value.active_operation_kind = "compact"
        value.compacting = True
        with mock.patch.object(value, "_checkpoint_session") as checkpoint:
            accepted = value.command({
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "ABORT",
                "payload": {"targetOperationId": target},
            })
        self.assertTrue(accepted["accepted"])
        self.assertTrue(value.child.stopped)
        self.assertIsNone(value.active_operation_id)
        self.assertFalse(value.compacting)
        checkpoint.assert_called_once_with("SESSION_COMPACTION_FAILED", target)
        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "SESSION_COMPACTION_FAILED"]
        self.assertEqual(1, len(terminal))
        self.assertTrue(terminal[0]["payload"]["cancelled"])

        unconfirmed = fake_bridge()
        unconfirmed.child = FakeChild(stop_result=False)
        unconfirmed.active_operation_id = target
        unconfirmed.active_operation_kind = "compact"
        unconfirmed.compacting = True
        with self.assertRaises(common.PiDeckError) as raised:
            unconfirmed.command({
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "ABORT",
                "payload": {"targetOperationId": target},
            })
        self.assertEqual("ABORT_UNCONFIRMED", raised.exception.code)
        self.assertTrue(unconfirmed.compacting, "an unconfirmed stop must not claim cancellation")

    def test_prompt_stream_terminal_event_and_duplicate_rejection(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        accepted = value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "PROMPT",
                "payload": {
                    "message": "secret marker",
                    "sessionId": value.session_id,
                },
            }
        )
        self.assertTrue(accepted["accepted"])
        self.assertEqual("secret marker", value.child.sent[-1]["message"])
        with self.assertRaises(common.PiDeckError) as raised:
            value.command(
                {
                    "schemaVersion": 1,
                    "operationId": identifier,
                    "type": "PROMPT",
                    "payload": {"message": "must not replay"},
                }
            )
        self.assertEqual("DUPLICATE_OPERATION", raised.exception.code)

        value.handle_pi_message({"type": "agent_start"})
        with mock.patch.object(bridge.time, "monotonic", return_value=10.0):
            value.handle_pi_message(
                {
                    "type": "message_update",
                    "assistantMessageEvent": {"type": "text_delta", "delta": "Готово"},
                }
            )
        with mock.patch.object(bridge.time, "monotonic", return_value=12.0):
            value.handle_pi_message(
                {
                    "type": "message_end",
                    "message": {
                        "role": "assistant",
                        "content": [{"type": "text", "text": "Готово"}],
                        "usage": {"output": 40},
                    },
                }
            )
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {
                    "type": "toolcall_end",
                    "toolCall": {
                        "id": "tool-1",
                        "name": "read",
                        "arguments": {"path": "README.md"},
                    },
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})
        _gap, events = value.journal.after(0, 0)
        event_types = [event["type"] for event in events]
        self.assertIn("MODEL_OUTPUT_DELTA", event_types)
        self.assertIn("TOOL_CALL_REQUESTED", event_types)
        requested = [
            event for event in events if event["type"] == "TOOL_CALL_REQUESTED"
        ][-1]
        self.assertEqual("tool-1", requested["payload"]["toolCallId"])
        self.assertEqual("read", requested["payload"]["toolName"])
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual("Готово", terminal[-1]["payload"]["answer"])
        self.assertEqual(40, terminal[-1]["payload"]["outputTokens"])
        self.assertEqual(2_000, terminal[-1]["payload"]["decodeDurationMs"])
        self.assertEqual(20.0, terminal[-1]["payload"]["tokensPerSecond"])
        self.assertFalse(terminal[-1]["payload"]["speedEstimated"])
        self.assertIsNone(value.active_operation_id)

    def test_reasoning_reports_only_counts_before_text_and_uses_provider_total(self):
        value = fake_bridge()
        op = operation_id()
        value.command({"schemaVersion": 1, "operationId": op, "type": "PROMPT",
                       "payload": {"message": "Return a short status"}})

        def send(at, kind, delta):
            with mock.patch.object(bridge.time, "monotonic", return_value=at):
                value.handle_pi_message({"type": "message_update", "assistantMessageEvent": {
                    "type": kind, "delta": delta, "partial": {"thinking": "PRIVATE"}}})

        send(1, "thinking_start", None)
        send(2, "thinking_delta", "")
        send(3, "thinking_delta", 99)
        for i in range(121):
            send(10 + i / 40, "thinking_delta", "PRIVATE")
        _, events = value.journal.after(0, 0)
        metrics = [e for e in events if e["type"] == "DIAGNOSTIC"]
        self.assertTrue(2 <= len(metrics) <= 7)
        self.assertTrue(all(e["operationId"] == op for e in metrics))
        self.assertEqual({"hiddenChars": 847, "decodeDurationMs": 3000}, metrics[-1]["payload"])
        self.assertFalse(any(e["type"] == "MODEL_OUTPUT_DELTA" for e in events))
        self.assertEqual("", value.last_answer)

        send(13.1, "thinking_delta", "tail")
        send(13.2, "text_delta", "Готово")
        with mock.patch.object(bridge.time, "monotonic", return_value=14):
            value.handle_pi_message({"type": "message_end", "message": {
                "role": "assistant", "content": [{"type": "thinking", "thinking": "PRIVATE"},
                {"type": "text", "text": "Готово"}], "usage": {"output": 124, "reasoning": 122}}})
        value.handle_pi_message({"type": "agent_settled"})
        _, events = value.journal.after(0, 0)
        visible = [e for e in events if e["type"] == "MODEL_OUTPUT_DELTA"]
        self.assertEqual(["Готово"], [e["payload"]["delta"] for e in visible])
        final_count = [e for e in events if "hiddenChars" in e["payload"]][-1]
        self.assertEqual(851, final_count["payload"]["hiddenChars"])
        self.assertLess(final_count["sequence"], visible[0]["sequence"])
        self.assertNotIn("PRIVATE", bridge.EVENT_JOURNAL.read_text())
        result = next(e["payload"] for e in events if e["type"] == "TURN_COMPLETED")
        self.assertEqual("Готово", result["answer"])
        self.assertEqual((124, 4000, 31.0, False), tuple(result[k] for k in
                         ("outputTokens", "decodeDurationMs", "tokensPerSecond", "speedEstimated")))

    def test_tool_argument_stream_has_a_distinct_label_without_arguments(self):
        value = fake_bridge()
        value.command({"schemaVersion": 1, "operationId": operation_id(), "type": "PROMPT",
                       "payload": {"message": "Read a file"}})
        value.handle_pi_message({"type": "message_update",
                                 "assistantMessageEvent": {"type": "toolcall_delta", "delta": "PRIVATE"}})
        _, events = value.journal.after(0, 0)
        self.assertEqual([{"hiddenChars": 7, "decodeDurationMs": 0, "toolArgs": True}],
                         [e["payload"] for e in events if "hiddenChars" in e["payload"]])
        self.assertNotIn("PRIVATE", bridge.EVENT_JOURNAL.read_text())

    def test_hidden_counts_reset_between_messages_and_stop_on_abort(self):
        value = fake_bridge()
        def think(at):
            with mock.patch.object(bridge.time, "monotonic", return_value=at):
                value.handle_pi_message({"type": "message_update",
                                         "assistantMessageEvent": {"type": "thinking_delta", "delta": "abc"}})
        think(1)
        value.command({"schemaVersion": 1, "operationId": operation_id(), "type": "PROMPT",
                       "payload": {"message": "Read a file"}})
        think(2)
        with mock.patch.object(bridge.time, "monotonic", return_value=3):
            value.handle_pi_message({"type": "message_end", "message": {
                "role": "assistant", "content": [{"type": "toolCall", "name": "read"}],
                "stopReason": "toolUse", "usage": {"output": 4}}})
        think(20)
        value.abort_requested = True
        think(22)
        _, events = value.journal.after(0, 0)
        self.assertEqual([{"hiddenChars": 3, "decodeDurationMs": 0}] * 2,
                         [e["payload"] for e in events if "hiddenChars" in e["payload"]])

    def test_stream_deltas_are_coalesced_without_losing_text(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "PROMPT",
                "payload": {
                    "message": "Напиши длинный ответ",
                    "sessionId": value.session_id,
                },
            }
        )
        chunks = ["фрагмент-"] + [str(index % 10) for index in range(100)]
        with mock.patch.object(bridge, "OUTPUT_DELTA_FLUSH_SECONDS", 60.0):
            value.handle_pi_message(
                {
                    "type": "message_update",
                    "assistantMessageEvent": {
                        "type": "text_delta",
                        "delta": chunks[0],
                    },
                }
            )
            _gap, first_events = value.journal.after(0, 0)
            first_deltas = [
                event for event in first_events
                if event["type"] == "MODEL_OUTPUT_DELTA"
            ]
            self.assertEqual([chunks[0]], [event["payload"]["delta"] for event in first_deltas])

            for chunk in chunks[1:]:
                value.handle_pi_message(
                    {
                        "type": "message_update",
                        "assistantMessageEvent": {
                            "type": "text_delta",
                            "delta": chunk,
                        },
                    }
                )
            _gap, buffered_events = value.journal.after(0, 0)
            self.assertEqual(
                1,
                sum(event["type"] == "MODEL_OUTPUT_DELTA" for event in buffered_events),
            )

            answer = "".join(chunks)
            value.handle_pi_message(
                {
                    "type": "message_end",
                    "message": {
                        "role": "assistant",
                        "content": [{"type": "text", "text": answer}],
                        "stopReason": "stop",
                    },
                }
            )
            value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        deltas = [
            event["payload"]["delta"]
            for event in events
            if event["type"] == "MODEL_OUTPUT_DELTA"
        ]
        self.assertEqual(2, len(deltas))
        self.assertEqual(answer, "".join(deltas))
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(answer, terminal[-1]["payload"]["answer"])
        self.assertEqual([], value._pending_output_delta)
        self.assertEqual(0, value._pending_output_delta_bytes)

    def test_state_health_probe_does_not_hold_the_turn_lock(self) -> None:
        value = fake_bridge()
        health_started = threading.Event()
        release_health = threading.Event()
        state_result: list[dict] = []

        def slow_status() -> dict:
            health_started.set()
            release_health.wait(2)
            return {"schemaVersion": 1, "state": "READY"}

        with mock.patch.object(bridge, "read_server_status", side_effect=slow_status):
            state_thread = threading.Thread(target=lambda: state_result.append(value.state()))
            state_thread.start()
            self.assertTrue(health_started.wait(1))

            message_thread = threading.Thread(
                target=lambda: value.handle_pi_message({"type": "turn_start"})
            )
            message_thread.start()
            message_thread.join(0.5)
            message_blocked = message_thread.is_alive()
            release_health.set()
            message_thread.join(2)
            state_thread.join(2)

        self.assertFalse(message_blocked, "state health I/O held the Pi message lock")
        self.assertFalse(message_thread.is_alive())
        self.assertFalse(state_thread.is_alive())
        self.assertEqual("READY", state_result[0]["server"]["state"])

    def test_stale_pi_child_callbacks_cannot_mutate_a_new_turn(self) -> None:
        value = fake_bridge()
        stale_child = value.child
        current_child = FakeChild()
        value.child = current_child
        current_operation = operation_id()
        value.active_operation_id = current_operation
        value.active_operation_kind = "prompt"

        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "С"},
            },
            source=stale_child,
        )
        value.handle_pi_message({"type": "agent_settled"}, source=stale_child)
        value.handle_pi_exit(9, False, source=stale_child)

        self.assertEqual(current_operation, value.active_operation_id)
        self.assertEqual("", value.last_answer)
        _gap, events = value.journal.after(0, 0)
        self.assertFalse(any(
            event["type"] in {"MODEL_OUTPUT_DELTA", "TURN_COMPLETED", "TURN_FAILED", "PI_EXITED"}
            for event in events
        ))

        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "Н"},
            },
            source=current_child,
        )
        self.assertEqual("Н", value.last_answer)

    def test_quiet_stream_delta_flushes_within_the_time_bound(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        flushed = threading.Event()
        original_append = value.journal.append

        def observe_append(*args, **kwargs):
            event = original_append(*args, **kwargs)
            if args[0] == "MODEL_OUTPUT_DELTA" and args[3].get("delta") == "следом":
                flushed.set()
            return event

        with (
            mock.patch.object(bridge, "OUTPUT_DELTA_FLUSH_SECONDS", 0.02),
            mock.patch.object(value.journal, "append", side_effect=observe_append),
        ):
            value.handle_pi_message(
                {
                    "type": "message_update",
                    "assistantMessageEvent": {
                        "type": "text_delta",
                        "delta": "Старт",
                    },
                }
            )
            value.handle_pi_message(
                {
                    "type": "message_update",
                    "assistantMessageEvent": {
                        "type": "text_delta",
                        "delta": "следом",
                    },
                }
            )
            self.assertTrue(flushed.wait(0.5), "quiet delta remained buffered")

        _gap, events = value.journal.after(0, 0)
        deltas = [
            event["payload"]["delta"]
            for event in events
            if event["type"] == "MODEL_OUTPUT_DELTA"
        ]
        self.assertEqual(["Старт", "следом"], deltas)

    def test_lone_initial_letter_is_not_published_before_more_text(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"

        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "О"},
            }
        )
        _gap, held_events = value.journal.after(0, 0)
        self.assertFalse(any(
            event["type"] == "MODEL_OUTPUT_DELTA" for event in held_events
        ))
        self.assertIsNone(value._output_delta_timer)

        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {
                    "type": "text_delta",
                    "delta": "твет продолжен",
                },
            }
        )
        _gap, released_events = value.journal.after(0, 0)
        deltas = [
            event["payload"]["delta"]
            for event in released_events
            if event["type"] == "MODEL_OUTPUT_DELTA"
        ]
        self.assertEqual(["Ответ продолжен"], deltas)

    def test_explicit_single_letter_answer_streams_immediately(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.single_letter_answer_allowed = True

        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "Ω"},
            }
        )

        _gap, events = value.journal.after(0, 0)
        deltas = [
            event["payload"]["delta"]
            for event in events
            if event["type"] == "MODEL_OUTPUT_DELTA"
        ]
        self.assertEqual(["Ω"], deltas)

    def test_pending_stream_delta_precedes_tool_control_event(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        with mock.patch.object(bridge, "OUTPUT_DELTA_FLUSH_SECONDS", 60.0):
            for delta in ("часть ", "ответа"):
                value.handle_pi_message(
                    {
                        "type": "message_update",
                        "assistantMessageEvent": {
                            "type": "text_delta",
                            "delta": delta,
                        },
                    }
                )
            value.handle_pi_message(
                {
                    "type": "message_update",
                    "assistantMessageEvent": {
                        "type": "toolcall_end",
                        "toolCall": {
                            "id": "tool-after-text",
                            "name": "read",
                            "arguments": {"path": "README.md"},
                        },
                    },
                }
            )

        _gap, events = value.journal.after(0, 0)
        relevant = [
            event for event in events
            if event["type"] in {"MODEL_OUTPUT_DELTA", "TOOL_CALL_REQUESTED"}
        ]
        self.assertEqual(
            ["MODEL_OUTPUT_DELTA", "MODEL_OUTPUT_DELTA", "TOOL_CALL_REQUESTED"],
            [event["type"] for event in relevant],
        )
        self.assertEqual(
            "часть ответа",
            "".join(
                event["payload"]["delta"]
                for event in relevant
                if event["type"] == "MODEL_OUTPUT_DELTA"
            ),
        )

    def test_tool_markup_detection_matches_only_text_that_imitates_a_call(self) -> None:
        positives = (
            '<tool_call>\n{"name": "read", "arguments": {"path": "README.md"}}\n</tool_call>',
            '```json\n{"name": "code_nav", "arguments": {"query": "divide"}}\n```',
            '{"name": "run_tests", "parameters": {"path": "tests"}}',
            "```bash\nread src/counter.py\n```",
            "```\ncode_nav divide\n```",
            "Сейчас проверю.\n[TOOL_CALLS][{\"name\": \"weather\", \"arguments\": {}}]",
            '<|tool_call_start|>[read(path="a.py")]<|tool_call_end|>',
        )
        negatives = (
            "Функция divide определена в src/calculator.py:12.",
            "```python\ndef sort_list(items):\n    return sorted(items)\n```",
            "```bash\nls -la\n```",
            "```bash\nread -r line < input.txt\n```",
            'Пример JSON: {"name": "Alice", "age": 30}',
            "Прочитай файл README.md и ответь кратко.",
            "",
        )
        for text in positives:
            self.assertTrue(bridge.looks_like_tool_markup(text), text)
        for text in negatives:
            self.assertFalse(bridge.looks_like_tool_markup(text), text)

    def test_tool_markup_as_text_retries_once_and_is_never_shown_as_an_answer(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Найди функцию divide и укажи файл",
                    "sessionId": value.session_id,
                },
            }
        )
        markup = {
            "role": "assistant",
            "content": [{
                "type": "text",
                "text": '<tool_call>\n{"name": "code_nav", "arguments": {"query": "divide"}}\n</tool_call>',
            }],
            "stopReason": "stop",
        }
        value.handle_pi_message({"type": "message_end", "message": markup})

        self.assertEqual("", value.last_answer)
        self.assertIn("настоящий tool call", value.answer_retry_message)
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual("tool_markup_as_text", rejected[-1]["payload"]["reason"])
        self.assertTrue(rejected[-1]["payload"]["willRetry"])

        value.handle_pi_message({"type": "message_end", "message": markup})
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual(2, len(rejected))
        self.assertFalse(rejected[-1]["payload"]["willRetry"])
        self.assertIn("текстом", value.active_failed_reason)
        self.assertEqual("", value.last_answer)

    def test_single_letter_answer_retries_once_and_never_completes_as_a_fragment(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Объясни устройство RPC bridge",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "О"},
            }
        )
        fragment = {
            "role": "assistant",
            "content": [{"type": "text", "text": "О"}],
            "stopReason": "stop",
        }
        value.handle_pi_message({"type": "message_end", "message": fragment})

        self.assertEqual("", value.last_answer)
        self.assertIn("одной букве", value.answer_retry_message)
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual("single_letter", rejected[-1]["payload"]["reason"])

        # Pi emits agent_end and agent_settled before it can consume stdin sent from
        # message_end. The retry must therefore be dispatched only after settled, as a
        # fresh prompt in the same session. That fallback must restore neither the
        # rejected fragment nor an earlier tool preamble.
        preamble = {
            "role": "assistant",
            "content": [
                {"type": "text", "text": "Сейчас проверю."},
                {
                    "type": "toolCall",
                    "id": "tool-before-fragment",
                    "name": "read",
                    "arguments": {"path": "README.md"},
                },
            ],
            "stopReason": "toolUse",
        }
        value.handle_pi_message(
            {"type": "agent_end", "messages": [preamble, fragment]}
        )
        self.assertEqual("", value.last_answer)
        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])
        self.assertTrue(retry["message"].startswith(bridge.INTERNAL_RETRY_PREFIX))
        self.assertIn("одной букве", retry["message"])
        self.assertIsNotNone(value.active_operation_id)
        _gap, events = value.journal.after(0, 0)
        self.assertFalse(any(
            event["type"] in {"TURN_COMPLETED", "TURN_FAILED"}
            for event in events
        ))
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "К"}],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])
        self.assertIn("обрывком", terminal[-1]["payload"]["error"])
        self.assertFalse(
            any(event["type"] == "TURN_COMPLETED" for event in events)
        )

    def test_required_sentence_retries_one_token_word_and_keeps_terminal_authoritative(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Give a complete sentence defining a bridge.",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "Bridge"},
            }
        )
        fragment = {
            "role": "assistant",
            "content": [{"type": "text", "text": "Bridge"}],
            "stopReason": "stop",
            # Qwen's tokenizer reports the visible one-word fragment as two
            # output tokens on the real device; word shape remains authoritative.
            "usage": {"output": 2},
        }
        value.handle_pi_message({"type": "message_end", "message": fragment})

        self.assertEqual("", value.last_answer)
        self.assertIn("коротком фрагменте", value.answer_retry_message)
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual("short_required_answer", rejected[-1]["payload"]["reason"])

        value.handle_pi_message({"type": "agent_end", "messages": [fragment]})
        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        full = "A bridge is a structure that connects two places across an obstacle."
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": full}],
                    "stopReason": "stop",
                    "usage": {"output": 14},
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(full, terminal[-1]["payload"]["answer"])

    def test_unrequested_one_word_answer_is_preserved(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Name the capital of France.",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "Paris"}],
                    "stopReason": "stop",
                    "usage": {"output": 1},
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual("Paris", terminal[-1]["payload"]["answer"])

    def test_agent_end_fallback_rejects_single_letter_without_message_end(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "О"},
            }
        )
        fragment = {
            "role": "assistant",
            "content": [{"type": "text", "text": "О"}],
            "stopReason": "stop",
        }

        value.handle_pi_message({"type": "agent_end", "messages": [fragment]})
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        self.assertFalse(any(
            event["type"] == "MODEL_OUTPUT_DELTA" for event in events
        ))
        self.assertFalse(any(
            event["type"] == "TURN_COMPLETED" for event in events
        ))
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual(["single_letter"], [
            event["payload"]["reason"] for event in rejected
        ])
        retry_prompts = [
            command for command in value.child.sent
            if command["type"] == "prompt"
            and command["id"].startswith("pideck-answer-retry:")
        ]
        self.assertEqual(1, len(retry_prompts))

    def test_agent_end_fallback_classifies_length_and_provider_error(self) -> None:
        length_value = fake_bridge()
        length_value.active_operation_id = operation_id()
        length_value.active_operation_kind = "prompt"
        length_message = {
            "role": "assistant",
            "content": [{"type": "text", "text": "Частичный ответ"}],
            "stopReason": "length",
        }
        length_value.handle_pi_message(
            {"type": "agent_end", "messages": [length_message]}
        )
        length_value.handle_pi_message({"type": "agent_settled"})
        _gap, length_events = length_value.journal.after(0, 0)
        self.assertFalse(any(
            event["type"] == "TURN_COMPLETED" for event in length_events
        ))
        self.assertEqual("", length_value.last_answer)

        error_value = fake_bridge()
        error_value.active_operation_id = operation_id()
        error_value.active_operation_kind = "prompt"
        error_message = {
            "role": "assistant",
            "content": [{"type": "text", "text": "Частичный ответ"}],
            "stopReason": "error",
            "errorMessage": "provider failed",
        }
        error_value.handle_pi_message(
            {"type": "agent_end", "messages": [error_message]}
        )
        error_value.handle_pi_message({"type": "agent_settled"})
        _gap, error_events = error_value.journal.after(0, 0)
        failed = [event for event in error_events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", failed[-1]["payload"]["answer"])
        self.assertFalse(any(
            event["type"] == "TURN_COMPLETED" for event in error_events
        ))

    def test_length_stopped_answer_is_retried_and_replaced(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Дай полный разбор",
                    "sessionId": value.session_id,
                },
            }
        )
        partial = "Начало ответа, которое оборвалось"
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": partial},
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": partial}],
                    "stopReason": "length",
                },
            }
        )
        self.assertEqual("", value.last_answer)
        self.assertIn("лимита вывода", value.answer_retry_message)

        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])

        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        answer = "Полный ответ после управляемого повтора."
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": answer}],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(answer, terminal[-1]["payload"]["answer"])

    def test_length_limited_attempts_survive_as_drafts_without_success_or_extra_retry(self) -> None:
        value = fake_bridge()
        value.command({
            "schemaVersion": 1, "operationId": operation_id(), "type": "PROMPT",
            "payload": {"message": "Поищи в сети новости про ai агентов",
                        "sessionId": value.session_id},
        })
        value.successful_live_tools.add("web_research")
        drafts = ["Первая новость и начало второй", "Короткий повтор с незаконченной ссылкой https://"]
        for partial in drafts:
            # A client may miss streaming deltas: the rejection must carry the authoritative text.
            value.handle_pi_message({"type": "message_end", "message": {
                "role": "assistant", "content": [{"type": "text", "text": partial}],
                "stopReason": "length", "usage": {"output": 256},
            }})
            value.handle_pi_message({"type": "agent_settled"})
        _gap, events = value.journal.after(0, 0)
        rejected = [event["payload"] for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"]
        self.assertEqual(drafts, [event["partialAnswer"] for event in rejected])
        self.assertEqual([True, False], [event["willRetry"] for event in rejected])
        self.assertEqual(2, len([command for command in value.child.sent if command["type"] == "prompt"]))
        self.assertFalse(any(event["type"] == "TURN_COMPLETED" for event in events))
        failure = [event["payload"] for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual(1, len(failure))
        self.assertEqual("", failure[0]["answer"])
        self.assertIn("лимита вывода", failure[0]["error"])

    def test_rejected_answer_retry_prompt_failure_finishes_original_turn(self) -> None:
        value = fake_bridge()
        original_operation = operation_id()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": original_operation,
                "type": "PROMPT",
                "payload": {
                    "message": "Дай содержательный ответ",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "О"}],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]

        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": False,
                "error": "busy",
            }
        )

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual(original_operation, terminal[-1]["operationId"])
        self.assertIn("busy", terminal[-1]["payload"]["error"])
        self.assertIsNone(value.active_operation_id)

    def test_pi_auto_retry_cancels_pending_bridge_retry(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Дай содержательный ответ",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "О"}],
                    "stopReason": "stop",
                },
            }
        )
        self.assertIsNotNone(value.answer_retry_message)

        answer = "Pi самостоятельно восстановил полный ответ."
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": answer}],
                    "stopReason": "stop",
                },
            }
        )
        self.assertIsNone(value.answer_retry_message)
        value.handle_pi_message({"type": "agent_settled"})

        retry_prompts = [
            command
            for command in value.child.sent
            if command["type"] == "prompt"
            and command["id"].startswith("pideck-answer-retry:")
        ]
        self.assertEqual([], retry_prompts)
        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(answer, terminal[-1]["payload"]["answer"])

    def test_provider_error_partial_is_never_completed_as_an_answer(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {
                    "type": "text_delta",
                    "delta": "Частичный сломанный ответ",
                },
            }
        )
        failed_message = {
            "role": "assistant",
            "content": [{"type": "text", "text": "Частичный сломанный ответ"}],
            "stopReason": "error",
            "errorMessage": "provider disconnected",
        }
        value.handle_pi_message({"type": "message_end", "message": failed_message})
        preamble = {
            "role": "assistant",
            "content": [
                {"type": "text", "text": "Сейчас проверю."},
                {
                    "type": "toolCall",
                    "id": "tool-before-provider-error",
                    "name": "read",
                    "arguments": {"path": "README.md"},
                },
            ],
            "stopReason": "toolUse",
        }
        value.handle_pi_message(
            {"type": "agent_end", "messages": [preamble, failed_message]}
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        rejected = [event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"]
        self.assertEqual("provider_error", rejected[-1]["payload"]["reason"])
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])
        self.assertIn("disconnected", terminal[-1]["payload"]["error"].casefold())
        self.assertFalse(any(event["type"] == "TURN_COMPLETED" for event in events))

    def test_empty_provider_error_fails_explicitly(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [],
                    "stopReason": "error",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        self.assertTrue(any(event["type"] == "TURN_FAILED" for event in events))
        self.assertFalse(any(event["type"] == "TURN_COMPLETED" for event in events))

    def test_provider_auto_retry_replaces_recoverable_error(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [],
                    "stopReason": "error",
                },
            }
        )
        answer = "Полный ответ после автоматического provider retry."
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": answer}],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(answer, terminal[-1]["payload"]["answer"])
        self.assertFalse(any(event["type"] == "TURN_FAILED" for event in events))

    def test_empty_provider_retry_does_not_clear_recoverable_error(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [],
                    "stopReason": "error",
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        failed = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", failed[-1]["payload"]["answer"])
        self.assertFalse(any(event["type"] == "TURN_COMPLETED" for event in events))

    def test_unexpected_provider_abort_fails_instead_of_completing(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "Оборвано"}],
                    "stopReason": "aborted",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])
        self.assertIn("прервал", terminal[-1]["payload"]["error"])

    def test_abort_does_not_dispatch_a_pending_answer_retry(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Дай содержательный ответ",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "О"}],
                    "stopReason": "stop",
                },
            }
        )
        value.abort_requested = True
        value.handle_pi_message({"type": "agent_settled"})

        retry_prompts = [
            command
            for command in value.child.sent
            if command["type"] == "prompt"
            and command["id"].startswith("pideck-answer-retry:")
        ]
        self.assertEqual([], retry_prompts)
        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_ABORTED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])

    def test_failed_abort_send_keeps_abort_state_and_arms_fallback(self) -> None:
        value = fake_bridge()
        target = operation_id()
        value.active_operation_id = target
        value.active_operation_kind = "prompt"
        value.child.send = mock.Mock(
            side_effect=common.PiDeckError("RPC_EOF", "closed")
        )

        with mock.patch.object(bridge.threading, "Thread") as thread_class:
            with self.assertRaises(common.PiDeckError):
                value._abort(
                    operation_id(),
                    {"targetOperationId": target},
                )

        self.assertTrue(value.abort_requested)
        thread_class.assert_called_once()
        thread_class.return_value.start.assert_called_once()

    def test_shutdown_terminalizes_active_turn_and_rejects_new_commands(self) -> None:
        value = fake_bridge()
        active = operation_id()
        value.active_operation_id = active
        value.active_operation_kind = "prompt"
        value.last_answer = "О"
        value.answer_retry_message = bridge.SINGLE_LETTER_RETRY_MESSAGE

        value.shutdown()

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual(active, terminal[-1]["operationId"])
        self.assertEqual("", terminal[-1]["payload"].get("answer", ""))
        self.assertIsNone(value.active_operation_id)
        self.assertIsNone(value.answer_retry_message)
        sent_before = list(value.child.sent)
        with self.assertRaisesRegex(common.PiDeckError, "stopping"):
            value.command(
                {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "type": "PROMPT",
                    "payload": {
                        "message": "Не должен быть принят",
                        "sessionId": value.session_id,
                    },
                }
            )
        self.assertEqual(sent_before, value.child.sent)

    def test_shutdown_does_not_claim_an_unconfirmed_child_exit(self) -> None:
        value = fake_bridge()
        value.child = FakeChild(stop_result=False)

        value.shutdown()

        _gap, events = value.journal.after(0, 0)
        errors = [event for event in events if event["type"] == "BRIDGE_ERROR"]
        self.assertEqual("PI_STOP_UNCONFIRMED", errors[-1]["payload"]["code"])
        self.assertFalse(any(event["type"] == "PI_EXITED" for event in events))

    def test_stop_bridge_preserves_metadata_when_child_exit_is_unconfirmed(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-bridge-") as directory:
            root = Path(directory)
            bridge_metadata = root / "bridge.json"
            child_metadata = root / "child.json"
            system_prompt = root / "prompt.txt"
            bridge_metadata.write_text('{"kind":"bridge"}', encoding="utf-8")
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            system_prompt.write_text("prompt", encoding="utf-8")
            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(
                    bridge, "process_alive", side_effect=[False, True]
                ),
                mock.patch.object(bridge, "terminate_exact", return_value=False),
            ):
                with self.assertRaisesRegex(
                    common.PiDeckError, "did not confirm process exit"
                ):
                    bridge.stop_bridge()

            self.assertTrue(bridge_metadata.is_file())
            self.assertTrue(child_metadata.is_file())
            self.assertTrue(system_prompt.is_file())

    def test_stop_bridge_reconciles_live_child_without_bridge_metadata(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-orphan-") as directory:
            root = Path(directory)
            bridge_metadata = root / "bridge.json"
            child_metadata = root / "child.json"
            system_prompt = root / "prompt.txt"
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            system_prompt.write_text("prompt", encoding="utf-8")
            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(
                    bridge, "_shutdown_unidentified_bridge", return_value=False
                ),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(
                    bridge, "terminate_exact", return_value=True
                ) as terminate_exact,
            ):
                result = bridge.stop_bridge()

            self.assertEqual(
                {"state": "STOPPED", "idempotent": False},
                result,
            )
            terminate_exact.assert_called_once_with({"kind": "child"})
            self.assertFalse(child_metadata.exists())
            self.assertFalse(system_prompt.exists())

    def test_stop_bridge_preserves_orphan_metadata_when_stop_is_unconfirmed(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-orphan-") as directory:
            root = Path(directory)
            bridge_metadata = root / "bridge.json"
            child_metadata = root / "child.json"
            system_prompt = root / "prompt.txt"
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            system_prompt.write_text("prompt", encoding="utf-8")
            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(
                    bridge, "_shutdown_unidentified_bridge", return_value=False
                ),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(bridge, "terminate_exact", return_value=False),
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge.stop_bridge()

            self.assertEqual("PI_CHILD_STOP_UNCONFIRMED", raised.exception.code)
            self.assertTrue(child_metadata.is_file())
            self.assertTrue(system_prompt.is_file())

    def test_stop_bridge_preserves_child_when_corrupt_bridge_owner_is_unknown(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-corrupt-") as directory:
            root = Path(directory)
            bridge_metadata = root / "bridge.json"
            child_metadata = root / "child.json"
            system_prompt = root / "prompt.txt"
            bridge_metadata.write_text("not-json", encoding="utf-8")
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            system_prompt.write_text("prompt", encoding="utf-8")
            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(
                    bridge,
                    "_shutdown_unidentified_bridge",
                    side_effect=common.PiDeckError(
                        "BRIDGE_STOP_UNCONFIRMED", "endpoint unavailable"
                    ),
                ),
                mock.patch.object(
                    bridge, "terminate_exact", return_value=True
                ) as terminate_exact,
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge.stop_bridge()

            self.assertEqual("BRIDGE_STOP_UNCONFIRMED", raised.exception.code)
            terminate_exact.assert_not_called()
            self.assertTrue(child_metadata.exists())
            self.assertTrue(bridge_metadata.is_file())
            self.assertTrue(system_prompt.is_file())

    def test_stop_bridge_authenticated_corrupt_owner_then_reconciles_child(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-corrupt-") as directory:
            root = Path(directory)
            bridge_metadata = root / "bridge.json"
            child_metadata = root / "child.json"
            system_prompt = root / "prompt.txt"
            bridge_metadata.write_text("not-json", encoding="utf-8")
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            system_prompt.write_text("prompt", encoding="utf-8")
            order: list[str] = []

            def authenticated_shutdown(*_args: object, **_kwargs: object) -> bool:
                order.append("shutdown")
                return True

            def terminate(_metadata: dict[str, object]) -> bool:
                order.append("terminate")
                return True

            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(
                    bridge,
                    "_shutdown_unidentified_bridge",
                    side_effect=authenticated_shutdown,
                ) as shutdown_unidentified,
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(bridge, "terminate_exact", side_effect=terminate),
            ):
                result = bridge.stop_bridge()

            self.assertEqual({"state": "STOPPED", "idempotent": False}, result)
            self.assertEqual(["shutdown", "terminate"], order)
            shutdown_unidentified.assert_called_once_with(8787, require_endpoint=True)
            self.assertFalse(child_metadata.exists())
            self.assertFalse(bridge_metadata.exists())
            self.assertFalse(system_prompt.exists())

    def test_unidentified_bridge_without_sidecars_fails_closed_on_listener(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-endpoint-") as directory:
            root = Path(directory)
            with (
                mock.patch.object(bridge, "BRIDGE_CONFIG", root / "config.json"),
                mock.patch.object(bridge, "BRIDGE_TOKEN", root / "token"),
                mock.patch.object(
                    bridge, "_loopback_listener_present", return_value=True
                ),
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge._shutdown_unidentified_bridge(
                        8787, require_endpoint=False
                    )

            self.assertEqual("BRIDGE_STOP_UNCONFIRMED", raised.exception.code)

    def test_unidentified_bridge_requires_explicit_port_in_saved_config(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-stop-endpoint-") as directory:
            root = Path(directory)
            config = root / "config.json"
            token = root / "token"
            config.write_text('{"schemaVersion":1}', encoding="utf-8")
            token.write_text("A" * 43, encoding="ascii")
            with (
                mock.patch.object(bridge, "BRIDGE_CONFIG", config),
                mock.patch.object(bridge, "BRIDGE_TOKEN", token),
                mock.patch.object(
                    bridge, "_loopback_listener_present", return_value=False
                ),
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge._shutdown_unidentified_bridge(
                        8787, require_endpoint=False
                    )

            self.assertEqual("BRIDGE_STOP_UNCONFIRMED", raised.exception.code)

    def test_bridge_lifecycle_lock_serializes_stop_calls(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-bridge-lock-") as directory:
            lifecycle_lock = Path(directory) / "lifecycle.lock"
            guard = threading.Lock()
            first_entered = threading.Event()
            active = 0
            maximum_active = 0
            failures: list[BaseException] = []

            def stopped() -> dict[str, object]:
                nonlocal active, maximum_active
                with guard:
                    active += 1
                    maximum_active = max(maximum_active, active)
                    first_entered.set()
                time.sleep(0.05)
                with guard:
                    active -= 1
                return {"state": "STOPPED", "idempotent": True}

            def invoke() -> None:
                try:
                    bridge.stop_bridge()
                except BaseException as error:  # pragma: no cover - asserted below
                    failures.append(error)

            with (
                mock.patch.object(bridge, "BRIDGE_LIFECYCLE_LOCK", lifecycle_lock),
                mock.patch.object(bridge, "_stop_bridge_locked", side_effect=stopped),
            ):
                first = threading.Thread(target=invoke)
                second = threading.Thread(target=invoke)
                first.start()
                self.assertTrue(first_entered.wait(1.0))
                second.start()
                first.join(2.0)
                second.join(2.0)

            self.assertFalse(first.is_alive())
            self.assertFalse(second.is_alive())
            self.assertEqual([], failures)
            self.assertEqual(1, maximum_active)

    def _grant_renewal_bootstrap(
        self, endpoint_answers: bool, server_key_sha256: str | None = None, same_grant: bool = False,
    ) -> tuple[dict, Path, Path, mock.Mock, mock.Mock]:
        root = Path(tempfile.mkdtemp(prefix="pideck-grant-renewal-"))
        self.addCleanup(shutil.rmtree, root, True)
        model = tiny_model(b"GGUF")
        token = "A" * 43
        token_sha256 = hashlib.sha256(bridge.validated_token(token)).hexdigest()
        system_prompt, _content = bridge.parse_system_prompt_request({})
        old_until = int(time.time() * 1000) + 60_000
        new_until = old_until if same_grant else old_until + 600_000
        existing = {
            "pid": 4242,
            "modelId": model["id"],
            "accessProfile": "autonomous",
            "autonomousUntilMs": old_until,
            "agentMode": "agent",
            "sessionId": None,
            "port": 8787,
            "tokenSha256": token_sha256,
            "serverKeySha256": server_key_sha256
            or hashlib.sha256(b"server-secret").hexdigest(),
            "piContextContractVersion": model_store.PI_CONTEXT_CONTRACT_VERSION,
            "compactionSettings": {},
            "systemPromptMode": system_prompt["systemPromptMode"],
            "systemPromptSha256": system_prompt["systemPromptSha256"],
            "systemPromptBytes": system_prompt["systemPromptBytes"],
        }
        bridge_metadata = root / "supervisor.json"
        bridge_config = root / "config.json"
        common.atomic_write_json(bridge_metadata, existing)
        common.atomic_write_json(
            bridge_config, {"schemaVersion": 1, "autonomousUntilMs": old_until}
        )
        server_key = root / "server.key"
        server_key.write_text("server-secret", encoding="ascii")

        def endpoint(_port, _token, path, body=None):
            if path == "/v1/grant" and endpoint_answers:
                return {"ok": True, "autonomousUntilMs": body["autonomousUntilMs"]}
            if path == "/v1/health" and endpoint_answers:
                return {"ok": True, "status": "ok"}
            return None

        with (
            mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
            mock.patch.object(bridge, "PI_CHILD_METADATA", root / "pi-child.json"),
            mock.patch.object(bridge, "BRIDGE_TOKEN", root / "token"),
            mock.patch.object(bridge, "BRIDGE_CONFIG", bridge_config),
            mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", root / "system-prompt.txt"),
            mock.patch.object(bridge, "BRIDGE_LIFECYCLE_LOCK", root / "lifecycle.lock"),
            mock.patch.object(bridge, "SERVER_API_KEY", server_key),
            mock.patch.object(bridge, "model_by_id", return_value=model),
            mock.patch.object(bridge, "ensure_pi_compaction_settings", return_value={}),
            mock.patch.object(bridge, "read_server_status", return_value={
                "state": "READY",
                "modelId": model["id"],
                "modelSha256": model["artifact"]["sha256"],
                "port": 8080,
            }),
            mock.patch.object(bridge, "strict_health"),
            mock.patch.object(bridge, "process_alive", return_value=True),
            mock.patch.object(bridge, "_bridge_endpoint", side_effect=endpoint),
            mock.patch.object(bridge, "terminate_exact", return_value=False) as terminate,
            mock.patch.object(bridge.subprocess, "Popen") as popen,
        ):
            request = {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "token": token,
                "modelId": model["id"],
                "accessProfile": "autonomous",
                "autonomousUntilMs": new_until,
                "port": 8787,
            }
            try:
                result = bridge.bootstrap_bridge(request)
            except common.PiDeckError as error:
                result = {"error": error.code}
        result["newUntil"] = new_until
        return result, bridge_metadata, bridge_config, terminate, popen

    def test_grant_renewal_keeps_the_live_pi_process(self) -> None:
        result, metadata, config, terminate, popen = self._grant_renewal_bootstrap(True)
        self.assertEqual("READY", result["state"])
        self.assertTrue(result["grantRenewed"])
        terminate.assert_not_called()
        popen.assert_not_called()
        self.assertEqual(result["newUntil"], common.read_json(metadata)["autonomousUntilMs"])
        self.assertEqual(result["newUntil"], common.read_json(config)["autonomousUntilMs"])

    def test_a_bridge_holding_an_old_server_key_is_never_reused(self) -> None:
        # The app was reinstalled: the model reloaded with a new per-start key while the Termux
        # bridge survived. Everything else matches, yet its Pi would answer every turn with 401.
        result, _metadata, _config, terminate, _popen = self._grant_renewal_bootstrap(
            True, server_key_sha256="0" * 64, same_grant=True,
        )
        terminate.assert_called_once()
        self.assertEqual("BRIDGE_BUSY", result["error"])

    def test_a_matching_bridge_with_the_current_server_key_is_reused(self) -> None:
        result, _metadata, _config, terminate, popen = self._grant_renewal_bootstrap(
            True, same_grant=True,
        )
        self.assertTrue(result["idempotent"])
        terminate.assert_not_called()
        popen.assert_not_called()

    def test_refused_grant_renewal_falls_back_to_exact_restart(self) -> None:
        result, metadata, _config, terminate, popen = self._grant_renewal_bootstrap(False)
        terminate.assert_called_once()
        self.assertEqual("BRIDGE_BUSY", result["error"])
        popen.assert_not_called()
        self.assertNotEqual(
            result["newUntil"], common.read_json(metadata)["autonomousUntilMs"]
        )

    def test_bootstrap_reconciles_orphan_before_spawning_supervisor(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-bootstrap-orphan-") as directory:
            root = Path(directory)
            model = tiny_model(b"GGUF")
            child_metadata = root / "pi-child.json"
            child_metadata.write_text('{"kind":"child"}', encoding="utf-8")
            server_key = root / "server.key"
            server_key.write_text("server-secret", encoding="ascii")
            bridge_metadata = root / "supervisor.json"
            bridge_token = root / "token"
            bridge_config = root / "config.json"
            system_prompt = root / "system-prompt.txt"
            lifecycle_lock = root / "lifecycle.lock"
            request = {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "token": "A" * 43,
                "modelId": model["id"],
                "accessProfile": "read_only",
                "port": 8787,
            }
            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", bridge_metadata),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_metadata),
                mock.patch.object(bridge, "BRIDGE_TOKEN", bridge_token),
                mock.patch.object(bridge, "BRIDGE_CONFIG", bridge_config),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", system_prompt),
                mock.patch.object(bridge, "BRIDGE_LIFECYCLE_LOCK", lifecycle_lock),
                mock.patch.object(bridge, "SERVER_API_KEY", server_key),
                mock.patch.object(bridge, "model_by_id", return_value=model),
                mock.patch.object(
                    bridge, "ensure_pi_compaction_settings", return_value={}
                ),
                mock.patch.object(
                    bridge,
                    "read_server_status",
                    return_value={
                        "state": "READY",
                        "modelId": model["id"],
                        "modelSha256": model["artifact"]["sha256"],
                        "port": 8080,
                    },
                ),
                mock.patch.object(bridge, "strict_health"),
                mock.patch.object(
                    bridge, "_shutdown_unidentified_bridge", return_value=False
                ),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(bridge, "terminate_exact", return_value=False),
                mock.patch.object(bridge.subprocess, "Popen") as popen,
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge.bootstrap_bridge(request)

            self.assertEqual("PI_CHILD_STOP_UNCONFIRMED", raised.exception.code)
            popen.assert_not_called()
            self.assertTrue(child_metadata.is_file())
            self.assertFalse(bridge_token.exists())
            self.assertFalse(bridge_config.exists())
            self.assertFalse(system_prompt.exists())

    def test_child_reconcile_does_not_unlink_replacement_metadata(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-child-cas-") as directory:
            metadata_path = Path(directory) / "pi-child.json"
            inspected = {"owner": "old"}
            replacement = {"owner": "new"}
            common.atomic_write_json(metadata_path, inspected)

            def terminate(_metadata: dict) -> bool:
                common.atomic_write_json(metadata_path, replacement)
                return True

            with (
                mock.patch.object(bridge, "PI_CHILD_METADATA", metadata_path),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(bridge, "terminate_exact", side_effect=terminate),
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge._reconcile_recorded_pi_child()

            self.assertEqual("PI_CHILD_STATE_CHANGED", raised.exception.code)
            self.assertEqual(replacement, common.read_json(metadata_path))

    def test_stop_does_not_unlink_replacement_supervisor_metadata(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pideck-supervisor-cas-") as directory:
            root = Path(directory)
            metadata_path = root / "supervisor.json"
            child_path = root / "pi-child.json"
            prompt_path = root / "system-prompt.txt"
            lifecycle_lock = root / "lifecycle.lock"
            inspected = {"owner": "old"}
            replacement = {"owner": "new"}
            common.atomic_write_json(metadata_path, inspected)
            prompt_path.write_text("prompt", encoding="utf-8")

            def terminate(_metadata: dict) -> bool:
                common.atomic_write_json(metadata_path, replacement)
                return True

            with (
                mock.patch.object(bridge, "BRIDGE_METADATA", metadata_path),
                mock.patch.object(bridge, "PI_CHILD_METADATA", child_path),
                mock.patch.object(bridge, "SYSTEM_PROMPT_FILE", prompt_path),
                mock.patch.object(bridge, "BRIDGE_LIFECYCLE_LOCK", lifecycle_lock),
                mock.patch.object(bridge, "process_alive", return_value=True),
                mock.patch.object(bridge, "terminate_exact", side_effect=terminate),
            ):
                with self.assertRaises(common.PiDeckError) as raised:
                    bridge.stop_bridge()

            self.assertEqual("BRIDGE_STATE_CHANGED", raised.exception.code)
            self.assertEqual(replacement, common.read_json(metadata_path))
            self.assertTrue(prompt_path.is_file())

    def test_explicit_single_letter_request_is_preserved(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Ответь одной буквой: A или B.",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "A"}],
                    "stopReason": "stop",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual("A", terminal[-1]["payload"]["answer"])
        self.assertFalse(any(
            event["type"] == "MODEL_OUTPUT_REJECTED" for event in events
        ))

    def test_markdown_only_answer_is_cleared_retried_once_and_replaced(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "PROMPT",
                "payload": {"message": "weather", "sessionId": value.session_id},
            }
        )
        value.handle_pi_message({"type": "agent_start"})
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "**"},
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "**"}],
                },
            }
        )

        self.assertEqual("", value.last_answer)
        self.assertIn("исходный запрос", value.answer_retry_message)
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual(1, len(rejected))
        self.assertTrue(rejected[-1]["payload"]["willRetry"])

        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {
                    "type": "text_delta",
                    "delta": "В Москве +28 °C.",
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "В Москве +28 °C."}],
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual("В Москве +28 °C.", terminal[-1]["payload"]["answer"])
        self.assertNotIn("**", terminal[-1]["payload"]["answer"])

    def test_second_markdown_only_answer_fails_instead_of_displaying_symbols(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {"message": "weather", "sessionId": value.session_id},
            }
        )
        value.handle_pi_message({"type": "agent_start"})
        invalid_message = {
            "type": "message_end",
            "message": {
                "role": "assistant",
                "content": [{"type": "text", "text": "**"}],
            },
        }
        value.handle_pi_message(invalid_message)
        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        value.handle_pi_message(invalid_message)
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual([True, False], [
            event["payload"]["willRetry"] for event in rejected
        ])
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])
        self.assertIn("дважды", terminal[-1]["payload"]["error"])
        self.assertEqual(
            1,
            len([
                command
                for command in value.child.sent
                if command["type"] == "prompt"
                and command["id"].startswith("pideck-answer-retry:")
            ]),
        )

    def test_live_data_answer_requires_tool_and_recovers_once(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "поищи в сети погоду в Москве и напиши здесь",
                    "sessionId": value.session_id,
                },
            }
        )
        refusal = {
            "type": "message_end",
            "message": {
                "role": "assistant",
                "content": [
                    {
                        "type": "text",
                        "text": "Я не могу искать погоду в интернете.",
                    }
                ],
            },
        }
        value.handle_pi_message(refusal)

        self.assertEqual("", value.last_answer)
        self.assertIn("weather", value.answer_retry_message)
        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual("live_tool_required", rejected[-1]["payload"]["reason"])
        self.assertEqual(
            ["weather", "web_research"],
            rejected[-1]["payload"]["requiredTools"],
        )

        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        value.handle_pi_message(
            {
                "type": "tool_execution_end",
                "toolName": "weather",
                "toolCallId": "weather-1",
                "isError": False,
                "result": "Москва: +18 °C",
            }
        )
        answer = "В Москве сейчас +18 °C по данным Open-Meteo."
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": answer}],
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual(answer, terminal[-1]["payload"]["answer"])

    def test_second_live_data_answer_without_tool_fails(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "поищи в сети погоду в Москве и напиши здесь",
                    "sessionId": value.session_id,
                },
            }
        )
        answer_without_tool = {
            "type": "message_end",
            "message": {
                "role": "assistant",
                "content": [{"type": "text", "text": "Наверное, сейчас тепло."}],
            },
        }
        value.handle_pi_message(answer_without_tool)
        value.handle_pi_message({"type": "agent_settled"})
        retry = value.child.sent[-1]
        self.assertEqual("prompt", retry["type"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": retry["id"],
                "command": "prompt",
                "success": True,
            }
        )
        value.handle_pi_message(answer_without_tool)
        value.handle_pi_message({"type": "agent_settled"})

        _gap, events = value.journal.after(0, 0)
        rejected = [
            event for event in events if event["type"] == "MODEL_OUTPUT_REJECTED"
        ]
        self.assertEqual(
            [True, False],
            [event["payload"]["willRetry"] for event in rejected],
        )
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("", terminal[-1]["payload"]["answer"])
        self.assertIn("сетевого инструмента", terminal[-1]["payload"]["error"])

    def test_web_cards_use_structured_metadata_even_when_preview_is_truncated(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        a, b, c = ("https://docs.example/" + topic for topic in ("a", "b", "c"))
        details = {
            "mode": "query", "resultCount": 3, "attemptedCount": 2, "expectedCount": 2,
            "partial": True, "readUrls": [b], "readCount": 1,
            "sources": [{"title": "First", "url": a}, {"title": "News\n\u202etoday", "url": b}],
            "excerpts": ["snippet only", "я" * 2000],
            "otherSources": [{"title": "Third", "url": c}],
            "private": "not evidence",
        }
        result = {"content": [{"type": "text", "text": "long" * 6000}], "details": details}
        for tool, failed in (("web_research", False), ("web_research", True), ("weather", False)):
            value.handle_pi_message({"type": "tool_execution_end", "toolName": tool,
                                     "toolCallId": "call", "isError": failed, "result": result})
        _, events = value.journal.after(0, 0)
        done = [event["payload"] for event in events if event["type"] == "TOOL_CALL_COMPLETED"]
        self.assertEqual(3, len(done))
        self.assertNotIn(b, done[0]["resultPreview"])
        sources = done[0]["webSources"]
        self.assertTrue(sources["partial"])
        self.assertEqual((3, 2, 1), (sources["resultCount"], sources["attemptedCount"], sources["readCount"]))
        self.assertEqual([a, b, c], [page["url"] for page in sources["sources"]])
        self.assertEqual([False, True, False], [page["read"] for page in sources["sources"]])
        self.assertEqual(["", "я" * 320, ""], [page["excerpt"] for page in sources["sources"]])
        self.assertEqual("News today", sources["sources"][1]["title"])
        self.assertNotIn("private", sources)
        self.assertNotIn("webSources", done[1])
        self.assertNotIn("webSources", done[2])

    def test_web_cards_direct_read_and_sensitive_or_inconsistent_metadata(self) -> None:
        page = {"title": "Docs", "url": "https://docs.example/entry#private-fragment"}
        direct = {"mode": "url", "characters": 400, "cached": True,
                  "sources": [page], "excerpts": ["Page excerpt"]}
        item = bridge._web_sources(direct)
        self.assertTrue(item["cached"])
        self.assertFalse(item["partial"])
        self.assertEqual(1, item["readCount"])
        self.assertEqual("https://docs.example/entry", item["sources"][0]["url"])
        for target in ("javascript:bad", "https://user:password@docs.example/a",
                       "https://docs.example/a?access_token=secret", "https://docs.example/?apiKey=value",
                       "https://[bad/]", "https://docs.example/a" + "x" * 2000):
            self.assertIsNone(bridge._web_sources({**direct, "sources": [{"url": target}]}))
        query = {"mode": "query", "resultCount": 1, "attemptedCount": 1, "expectedCount": 2,
                 "readCount": 1, "readUrls": [page["url"]], "sources": [page]}
        self.assertTrue(bridge._web_sources(query)["partial"])
        for change in ({"readUrls": ["https://unrelated.example/"]}, {"resultCount": 0},
                       {"readCount": 2}, {"sources": [None]}, {"expectedCount": 6}):
            self.assertIsNone(bridge._web_sources({**query, **change}))

    def test_failed_web_lookup_keeps_provider_status_and_rejects_unverified_answer(self):
        value = fake_bridge()
        value.command({"schemaVersion": 1, "operationId": operation_id(), "type": "PROMPT",
                       "payload": {"message": "Поищи новости про ИИ", "sessionId": value.session_id}})
        self.assertIn("web_research", value.required_live_tools)
        for text in ("DuckDuckGo temporarily unavailable (HTTP 202) private query", "blocked repeat"):
            value.handle_pi_message({"type": "tool_execution_end", "toolName": "web_research",
                                     "isError": True, "result": {"content": [{"type":"text","text":text}]}})
        value.handle_pi_message({"type": "message_end", "message": {"role":"assistant",
            "content":[{"type":"text","text":"Unverified answer"}]}})
        value.handle_pi_message({"type":"agent_settled"})
        _, events = value.journal.after(0, 0)
        payload = [e["payload"] for e in events if e["type"] == "TURN_FAILED"][-1]
        self.assertEqual("", payload["answer"])
        self.assertIn("HTTP 202", payload["error"])
        self.assertNotIn("private", payload["error"])
        self.assertEqual(1, sum(m["type"] == "prompt" for m in value.child.sent))

    def test_failed_live_tool_does_not_satisfy_current_data_request(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {
                    "message": "Какая погода в Москве?",
                    "sessionId": value.session_id,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "tool_execution_end",
                "toolName": "weather",
                "toolCallId": "weather-failed",
                "isError": True,
                "result": "network timeout",
            }
        )
        value.handle_pi_message(
            {
                "type": "message_end",
                "message": {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "Сейчас около +20 °C."}],
                },
            }
        )

        self.assertIsNotNone(value.answer_retry_message)
        value.handle_pi_message({"type": "agent_settled"})
        self.assertEqual("prompt", value.child.sent[-1]["type"])
        self.assertEqual(set(), value.successful_live_tools)

    def test_session_stats_are_bounded_and_emitted_without_message_content(self) -> None:
        value = fake_bridge()
        value.request_session_stats()
        request = value.child.sent[-1]
        self.assertEqual("get_session_stats", request["type"])

        value.handle_pi_message(
            {
                "type": "response",
                "id": request["id"],
                "command": "get_session_stats",
                "success": True,
                "data": {
                    "userMessages": 4,
                    "assistantMessages": 3,
                    "toolCalls": 2,
                    "privateTranscript": "must not cross the bridge",
                    "contextUsage": {
                        "tokens": 768,
                        "contextWindow": 1_024,
                    },
                },
            }
        )

        self.assertEqual(75, value.session_stats["contextUsage"]["percent"])
        self.assertNotIn("privateTranscript", value.session_stats)
        _gap, events = value.journal.after(0, 0)
        changed = [event for event in events if event["type"] == "SESSION_STATS_CHANGED"]
        self.assertEqual(768, changed[-1]["payload"]["contextUsage"]["tokens"])

        virtual = bridge.bounded_session_stats(
            {
                "contextUsage": {
                    "tokens": 768,
                    "contextWindow": 5_120,
                    "percent": 15,
                }
            },
            1_024,
        )
        self.assertEqual(1_024, virtual["contextUsage"]["contextWindow"])
        self.assertEqual(75, virtual["contextUsage"]["percent"])

    def test_manual_compaction_has_its_own_terminal_contract(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        accepted = value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "COMPACT",
                "payload": {"customInstructions": "Keep decisions and pending work."},
            }
        )
        self.assertTrue(accepted["accepted"])
        self.assertEqual("compact", value.child.sent[-1]["type"])
        self.assertEqual("compact", value.active_operation_kind)

        value.handle_pi_message({"type": "compaction_start", "reason": "manual"})
        value.handle_pi_message(
            {
                "type": "compaction_end",
                "reason": "manual",
                "result": {
                    "tokensBefore": 900,
                    "estimatedTokensAfter": 240,
                },
            }
        )
        value.handle_pi_message(
            {
                "type": "response",
                "id": identifier,
                "command": "compact",
                "success": True,
                "data": {
                    "tokensBefore": 900,
                    "estimatedTokensAfter": 240,
                },
            }
        )

        _gap, events = value.journal.after(0, 0)
        event_types = [event["type"] for event in events]
        self.assertIn("CONTEXT_COMPACTION_STARTED", event_types)
        self.assertIn("CONTEXT_COMPACTION_FINISHED", event_types)
        self.assertEqual("SESSION_COMPACTED", events[-1]["type"])
        self.assertIsNone(value.active_operation_id)
        self.assertEqual(240, value.session_stats["contextUsage"]["tokens"])

    def test_recovered_tool_error_does_not_fail_the_turn(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {"message": "say hi", "sessionId": value.session_id},
            }
        )
        value.handle_pi_message({"type": "agent_start"})
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "Привет"},
            }
        )
        value.handle_pi_message(
            {
                "type": "tool_execution_end",
                "toolName": "grep",
                "toolCallId": "tool-1",
                "isError": True,
                "result": "rg: /: Permission denied (os error 13)",
            }
        )
        # The model saw the error and recovered on the next call, so the turn stands.
        value.handle_pi_message(
            {
                "type": "tool_execution_end",
                "toolName": "grep",
                "toolCallId": "tool-2",
                "isError": False,
                "result": "3 matches",
            }
        )
        value.handle_pi_message({"type": "agent_settled"})
        _gap, events = value.journal.after(0, 0)
        event_types = [event["type"] for event in events]
        self.assertNotIn("TURN_FAILED", event_types)
        terminal = [event for event in events if event["type"] == "TURN_COMPLETED"]
        self.assertEqual("Привет", terminal[-1]["payload"]["answer"])
        self.assertNotIn("error", terminal[-1]["payload"])
        # The failing call is still reported on its own, so nothing is hidden.
        failed_calls = [
            event
            for event in events
            if event["type"] == "TOOL_CALL_COMPLETED" and event["payload"]["isError"]
        ]
        self.assertEqual("tool-1", failed_calls[-1]["payload"]["toolCallId"])

    def test_model_error_still_fails_the_turn(self) -> None:
        value = fake_bridge()
        value.command(
            {
                "schemaVersion": 1,
                "operationId": operation_id(),
                "type": "PROMPT",
                "payload": {"message": "say hi", "sessionId": value.session_id},
            }
        )
        value.handle_pi_message({"type": "agent_start"})
        value.handle_pi_message(
            {
                "type": "tool_execution_end",
                "toolName": "grep",
                "toolCallId": "tool-1",
                "isError": True,
                "result": "rg: /: Permission denied (os error 13)",
            }
        )
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {
                    "type": "error",
                    "error": "context window exceeded",
                },
            }
        )
        value.handle_pi_message({"type": "agent_settled"})
        _gap, events = value.journal.after(0, 0)
        terminal = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual("context window exceeded", terminal[-1]["payload"]["error"])

    def test_pi_uuid7_session_becomes_authoritative_and_accepts_prompt(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        accepted = value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "NEW_SESSION",
                "payload": {"sessionId": operation_id()},
            }
        )
        self.assertTrue(accepted["accepted"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": identifier,
                "command": "new_session",
                "success": True,
            }
        )
        state_request = value.child.sent[-1]
        self.assertEqual("get_state", state_request["type"])
        value.handle_pi_message(
            {
                "type": "response",
                "id": state_request["id"],
                "command": "get_state",
                "success": True,
                "data": {"sessionId": session_v7()},
            }
        )
        self.assertEqual(session_v7(), value.session_id)
        self.assertEqual(session_v7(), value.config["sessionId"])
        _gap, events = value.journal.after(0, 0)
        created = [event for event in events if event["type"] == "SESSION_CREATED"]
        self.assertEqual(session_v7(), created[-1]["payload"]["sessionId"])

        prompt_id = operation_id()
        result = value.command(
            {
                "schemaVersion": 1,
                "operationId": prompt_id,
                "type": "PROMPT",
                "payload": {
                    "message": "continue",
                    "sessionId": session_v7(),
                },
            }
        )
        self.assertTrue(result["accepted"])

    def test_abort_is_structured_and_terminal(self) -> None:
        value = fake_bridge()
        target = operation_id()
        value.active_operation_id = target
        value.active_operation_kind = "prompt"
        value._abort_fallback = lambda _target: None
        control = operation_id()
        response = value.command(
            {
                "schemaVersion": 1,
                "operationId": control,
                "type": "ABORT",
                "payload": {"targetOperationId": target},
            }
        )
        self.assertTrue(response["accepted"])
        self.assertEqual("abort", value.child.sent[-1]["type"])
        value.handle_pi_message({"type": "agent_settled"})
        _gap, events = value.journal.after(0, 0)
        self.assertEqual("TURN_ABORTED", events[-1]["type"])

    def test_test_verdict_transport_never_uses_exit_zero_as_success(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        for verdict in bridge.TEST_VERDICTS:
            receipt = {"schemaVersion": 1, "operationId": value.active_operation_id,
                       "status": verdict, "selected": 1, "passed": 1, "failed": 0,
                       "exitCode": 0, "terminationReason": "exited"}
            value.handle_pi_message({"type": "tool_execution_end", "toolName": "run_tests",
                                     "result": {"details": {"receipt": receipt}}})
            _gap, events = value.journal.after(0, 0)
            self.assertEqual(verdict, events[-1]["payload"]["verificationStatus"])
        for receipt in ({"status": 0}, {**receipt, "status": "passed", "selected": 0},
                        {**receipt, "operationId": operation_id(), "status": "passed"}):
            value.handle_pi_message({"type": "tool_execution_end", "toolName": "run_tests",
                                     "result": {"details": {"receipt": receipt}}})
            _gap, events = value.journal.after(0, 0)
            self.assertEqual("infra_error", events[-1]["payload"]["verificationStatus"])

    def test_new_prompt_does_not_inherit_previous_plan_authorization(self) -> None:
        value = fake_bridge()
        value.plan_ledger = {"schemaVersion": 1, "phase": "executing", "revision": operation_id(),
                             "goal": "previous task", "items": [{"text": "old work", "status": "active"}]}
        value._prompt(operation_id(), {"message": "a different task"})
        self.assertEqual("idle", value.plan_ledger["phase"])
        self.assertEqual([], value.plan_ledger["items"])

    def test_stale_plan_approval_does_not_cancel_or_start_new_revision(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        value.active_operation_id = identifier
        value.plan_ledger = {"schemaVersion": 1, "phase": "planned", "revision": "old", "items": []}
        value.pending_approvals["old-plan"] = {
            "operationId": identifier, "decision": {"kind": "plan"}, "planRevision": "old",
            "expiresMonotonic": time.monotonic() + 60, "title": "Execute?", "message": "old",
        }
        value.plan_ledger["revision"] = "new"
        before = dict(value.plan_ledger)
        with self.assertRaises(common.PiDeckError) as raised:
            value._approval_decision(identifier, {"approvalId": "old-plan", "confirmed": True})
        self.assertEqual("APPROVAL_PLAN_MISMATCH", raised.exception.code)
        self.assertEqual(before, value.plan_ledger)
        self.assertFalse(any(message.get("confirmed") for message in value.child.sent))

    def test_structured_plan_progress_requires_current_revision_scope_and_operation(self) -> None:
        value = fake_bridge()
        value.active_operation_id = operation_id()
        state = {"schemaVersion": 1, "phase": "executing", "operationId": value.active_operation_id,
                 "revision": operation_id(), "scopeFingerprint": "a" * 64,
                 "items": [{"text": "inspect source", "status": "active"}]}
        value.plan_ledger = bridge.bounded_plan_ledger(state)
        proof = {**state, "phase": "complete", "items": [{"text": "inspect source", "status": "verified",
                 "verificationKind": "inspection", "evidenceIds": [operation_id()], "snapshotId": "b" * 64}]}
        for key in ("revision", "scopeFingerprint", "operationId"):
            value._handle_extension_ui({"method": "setStatus", "statusKey": "pideck-plan-ledger",
                                        "statusText": json.dumps({**proof, key: "stale"})})
            self.assertEqual("executing", value.plan_ledger["phase"])
        value._handle_extension_ui({"method": "setStatus", "statusKey": "pideck-plan-ledger",
                                    "statusText": json.dumps(proof)})
        self.assertEqual("complete", value.plan_ledger["phase"])

    def test_plan_prompt_is_opt_in_read_only_then_tracks_android_approval(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        response = value.command(
            {
                "schemaVersion": 1,
                "operationId": identifier,
                "type": "PROMPT",
                "payload": {
                    "message": "repair the parser",
                    "sessionId": value.session_id,
                    "planRequested": True,
                },
            }
        )
        self.assertTrue(response["accepted"])
        self.assertEqual(
            bridge.PLAN_REQUEST_PREFIX + "repair the parser",
            value.child.sent[-1]["message"],
        )
        self.assertEqual("planning", value.plan_ledger["phase"])

        decision = bridge.DECISION_PREFIX + json.dumps(
            {
                "kind": "plan",
                "reason": "repair the parser",
                "preview": ["inspect parser", "repair parser", "run tests"],
            }
        ) + "\nread-only planning pass"
        with mock.patch.object(bridge.time, "monotonic", return_value=100.0):
            value._handle_extension_ui(
                {
                    "type": "extension_ui_request",
                    "id": "plan-approval",
                    "method": "confirm",
                    "title": "Execute?",
                    "message": decision,
                }
            )
        pending = value.pending_approvals["plan-approval"]
        self.assertEqual(
            bridge.PLAN_APPROVAL_TTL_SECONDS,
            pending["expiresMonotonic"] - 100.0,
        )
        self.assertEqual("planned", value.plan_ledger["phase"])
        value.last_answer = "Plan:\n1. inspect parser\n2. repair parser\n3. run tests"
        value.handle_pi_message({"type": "agent_settled"})
        self.assertEqual(identifier, value.active_operation_id)
        self.assertIn("plan-approval", value.pending_approvals)
        _gap, waiting_events = value.journal.after(0, 0)
        self.assertNotIn(
            "TURN_COMPLETED", [event["type"] for event in waiting_events]
        )
        pending["expiresMonotonic"] = time.monotonic() + 60.0
        value._approval_decision(
            identifier, {"approvalId": "plan-approval", "confirmed": True}
        )
        self.assertEqual("executing", value.plan_ledger["phase"])
        self.assertEqual("active", value.plan_ledger["items"][0]["status"])

        message = {
            "role": "assistant",
            "content": [{"type": "text", "text": "fixed\n[DONE:1] [DONE:2] [DONE:3]"}],
            "stopReason": "stop",
        }
        value._handle_assistant_message_end(message)
        self.assertEqual("unverified", value.plan_ledger["phase"])
        self.assertTrue(all(item["status"] == "done_unverified" for item in value.plan_ledger["items"]))
        self.assertEqual("fixed", value.last_answer)
        value.handle_pi_message({"type": "agent_settled"})
        self.assertIsNone(value.active_operation_id)
        _gap, completed_events = value.journal.after(0, 0)
        self.assertEqual("TURN_COMPLETED", completed_events[-1]["type"])

    def test_declined_plan_finishes_the_waiting_turn(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        value.active_operation_id = identifier
        value.active_operation_kind = "prompt"
        decision = bridge.DECISION_PREFIX + json.dumps(
            {
                "kind": "plan",
                "reason": "inspect only",
                "preview": ["inspect one", "inspect two", "report result"],
            }
        )
        value._handle_extension_ui(
            {
                "type": "extension_ui_request",
                "id": "plan-decline",
                "method": "confirm",
                "title": "Execute?",
                "message": decision,
            }
        )
        value.handle_pi_message({"type": "agent_settled"})
        self.assertEqual(identifier, value.active_operation_id)
        value._approval_decision(
            identifier, {"approvalId": "plan-decline", "confirmed": False}
        )
        self.assertIsNone(value.active_operation_id)
        self.assertEqual("cancelled", value.plan_ledger["phase"])
        _gap, events = value.journal.after(0, 0)
        self.assertEqual("TURN_COMPLETED", events[-1]["type"])

    def test_plan_prompt_is_rejected_outside_writable_agent_mode(self) -> None:
        for mode, profile in (("chat", "confirm_changes"), ("agent", "read_only")):
            value = fake_bridge()
            value.config["agentMode"] = mode
            value.config["accessProfile"] = profile
            with self.assertRaises(common.PiDeckError) as raised:
                value._prompt(
                    operation_id(),
                    {"message": "plan this", "planRequested": True},
                )
            self.assertEqual("PLAN_MODE_UNAVAILABLE", raised.exception.code)

    def test_abort_fallback_never_claims_terminal_before_confirmed_exit(self) -> None:
        value = fake_bridge()
        target = operation_id()
        value.active_operation_id = target
        value.abort_requested = True
        value.child = FakeChild(stop_result=False)
        with mock.patch.object(bridge.time, "monotonic", side_effect=[0.0, 9.0]):
            value._abort_fallback(target)
        _gap, events = value.journal.after(0, 0)
        self.assertNotIn("TURN_ABORTED", [event["type"] for event in events])
        self.assertEqual("BRIDGE_ERROR", events[-1]["type"])
        self.assertEqual("ABORT_UNCONFIRMED", events[-1]["payload"]["code"])
        self.assertEqual(target, value.active_operation_id)

    def test_ping_result_requires_a_matching_unexpired_android_approval(self) -> None:
        value = fake_bridge()
        op = operation_id()
        value._prompt(op, {"message": "Попингуй яндекс"})
        request = {"id": "ping1", "method": "input", "title": "pideck_ping",
                   "placeholder": "yandex.ru"}
        value._handle_extension_ui(request)
        event = value.journal.after(0, 0)[1][-1]
        self.assertEqual("APPROVAL_REQUESTED", event["type"])
        self.assertEqual({"kind": "ping", "host": "yandex.ru"}, event["payload"]["decision"])
        result = "Ответов 0/4, потери 100%. Задержку измерить не удалось."
        reply = {"approvalId": "ping1", "confirmed": True, "pingResult": result}
        for identifier, payload in [(operation_id(), reply), (op, {**reply, "pingResult": ""}),
                                    (op, {**reply, "pingResult": "a" * 2049})]:
            with self.assertRaises(common.PiDeckError):
                value._approval_decision(identifier, payload)
        value._approval_decision(op, reply)
        self.assertEqual(result, value.child.sent[-1]["value"])
        with self.assertRaises(common.PiDeckError):
            value._approval_decision(op, reply)
        value._handle_extension_ui({**request, "id": "ping2"})
        value._approval_decision(op, {**reply, "approvalId": "ping2", "confirmed": False})
        self.assertTrue(value.child.sent[-1]["cancelled"])
        self.assertNotIn("value", value.child.sent[-1])
        value.handle_pi_message({"type": "tool_execution_end", "toolName": "pideck_ping",
                                 "result": {"details": {"cancelled": True}}})
        trace = value.journal.after(0, 0)[1][-1]["payload"]
        self.assertEqual("cancelled", trace["verificationStatus"])
        self.assertNotIn("testReceipt", trace)
        value._handle_extension_ui({**request, "id": "ping3"})
        value.pending_approvals["ping3"]["expiresMonotonic"] = 0
        with self.assertRaises(common.PiDeckError):
            value._approval_decision(op, {**reply, "approvalId": "ping3"})
        self.assertTrue(value.child.sent[-1]["cancelled"])
        self.assertNotIn(result, bridge.AUDIT_LOG.read_text(encoding="utf-8"))

    def test_ping_rejects_shell_text_and_restricted_modes(self) -> None:
        for mode, profile, host in [
            ("chat", "confirm_changes", "yandex.ru"), ("agent", "read_only", "yandex.ru"),
            ("agent", "unknown", "yandex.ru"), ("agent", "confirm_changes", "x; pwd"),
            ("agent", "autonomous", "a.b\n"), ("agent", "confirm_changes", "a" * 254)
        ]:
            value = fake_bridge()
            value.config.update(agentMode=mode, accessProfile=profile)
            value.active_operation_id, value.active_operation_kind = operation_id(), "prompt"
            value._handle_extension_ui({"id": "invalid", "method": "input",
                                        "title": "pideck_ping", "placeholder": host})
            self.assertFalse(value.pending_approvals)
            self.assertTrue(value.child.sent[-1]["cancelled"])

    def test_approval_ttl_replay_and_restart_are_deny_by_default(self) -> None:
        value = fake_bridge()
        identifier = operation_id()
        value.active_operation_id = identifier
        value._handle_extension_ui(
            {
                "type": "extension_ui_request",
                "id": "approval-1",
                "method": "confirm",
                "title": "Write?",
                "message": "target=/tmp/file",
            }
        )
        response = value._approval_decision(
            identifier, {"approvalId": "approval-1", "confirmed": True}
        )
        self.assertTrue(response["confirmed"])
        with self.assertRaises(common.PiDeckError):
            value._approval_decision(
                identifier, {"approvalId": "approval-1", "confirmed": True}
            )

        value._handle_extension_ui(
            {
                "type": "extension_ui_request",
                "id": "approval-expired",
                "method": "confirm",
                "title": "Expired?",
                "message": "must deny",
            }
        )
        value.pending_approvals["approval-expired"]["expiresMonotonic"] = 0
        with self.assertRaises(common.PiDeckError) as raised:
            value._approval_decision(
                identifier,
                {"approvalId": "approval-expired", "confirmed": True},
            )
        self.assertEqual("APPROVAL_EXPIRED", raised.exception.code)
        self.assertEqual(
            {"type": "extension_ui_response", "id": "approval-expired", "cancelled": True},
            value.child.sent[-1],
        )

        value._handle_extension_ui(
            {
                "type": "extension_ui_request",
                "id": "approval-restart",
                "method": "confirm",
                "title": "Restart?",
                "message": "must deny",
            }
        )
        value.shutdown()
        self.assertTrue(value.child.stopped)
        self.assertNotIn("approval-restart", value.pending_approvals)
        audits = [
            json.loads(line)
            for line in bridge.AUDIT_LOG.read_text(encoding="utf-8").splitlines()
        ]
        self.assertFalse(audits[-1]["confirmed"])
        self.assertNotIn("must deny", audits[-1])

    def test_malformed_json_line_is_isolated_and_stdout_eof_is_reportable(self) -> None:
        class CaptureBridge:
            def __init__(self) -> None:
                self.messages: list[dict] = []
                self.errors: list[str] = []

            def handle_pi_message(self, value: dict, source=None) -> None:
                self.messages.append(value)

            def protocol_error(self, message: str, source=None) -> None:
                self.errors.append(message)

        owner = CaptureBridge()
        child = bridge.PiRpcChild(owner)  # type: ignore[arg-type]

        class StreamProcess:
            stdout = io.BytesIO(b"not-json\n{\"type\":\"agent_start\"}\n")

        child.process = StreamProcess()  # type: ignore[assignment]
        child._read_stdout()
        self.assertEqual([{"type": "agent_start"}], owner.messages)
        self.assertEqual(1, len(owner.errors))

        value = fake_bridge()
        value.active_operation_id = operation_id()
        value.active_operation_kind = "prompt"
        value._stats_request_id = "request-owned-by-exited-child"
        value.handle_pi_exit(9, False)
        _gap, events = value.journal.after(0, 0)
        self.assertIn("TURN_FAILED", [event["type"] for event in events])
        self.assertIsNone(value.active_operation_id)
        self.assertIsNone(value._stats_request_id)

    def test_stderr_flood_does_not_block_jsonl_stdout_reader(self) -> None:
        script = (
            "import json,sys;"
            "sys.stderr.write('x'*1048576);sys.stderr.flush();"
            "print(json.dumps({'type':'agent_start'}), flush=True)"
        )
        stderr_path = common.BASE / "logs" / "fake-pi.stderr.log"
        with stderr_path.open("wb") as stderr:
            process = subprocess.Popen(
                [sys.executable, "-c", script],
                stdout=subprocess.PIPE,
                stderr=stderr,
            )

            class CaptureBridge:
                messages: list[dict] = []
                errors: list[str] = []

                def handle_pi_message(self, value: dict, source=None) -> None:
                    self.messages.append(value)

                def protocol_error(self, message: str, source=None) -> None:
                    self.errors.append(message)

            owner = CaptureBridge()
            child = bridge.PiRpcChild(owner)  # type: ignore[arg-type]
            child.process = process
            child._read_stdout()
            process.wait(timeout=5)
            if process.stdout is not None:
                process.stdout.close()
        self.assertEqual([{"type": "agent_start"}], owner.messages)
        self.assertGreaterEqual(stderr_path.stat().st_size, 1024 * 1024)

    def test_event_rotation_gap_and_payload_truncation(self) -> None:
        with (
            mock.patch.object(bridge, "MAX_EVENTS", 3),
            mock.patch.object(bridge, "MAX_JOURNAL_TAIL", 2),
            mock.patch.object(bridge, "MAX_JOURNAL_BYTES", 100 * 1024 * 1024),
        ):
            journal = bridge.EventJournal(operation_id())
            for index in range(4):
                journal.append("DIAGNOSTIC", None, None, {"index": index})
            gap, events = journal.after(0, 0)
            self.assertTrue(gap)
            self.assertEqual([3, 4], [event["sequence"] for event in events])
            self.assertEqual((False, events), journal.after(2, 0))
            self.assertEqual((False, events[1:]), journal.after(3, 0))
            self.assertEqual((False, []), journal.after(4, 0))
            self.assertEqual((False, []), journal.after(5, 0))

        journal = bridge.EventJournal(operation_id())
        event = journal.append(
            "DIAGNOSTIC", None, None, {"text": "z" * (bridge.MAX_EVENT_BYTES + 1)}
        )
        self.assertTrue(event["payload"]["truncated"])

    def test_event_pages_fit_android_response_limit(self) -> None:
        journal = bridge.EventJournal(operation_id())
        for index in range(8):
            journal.append("MODEL_OUTPUT_DELTA", "turn", "session", {
                "delta": "x" * 150_000, "index": index,
            })
        cursor = 0
        received = []
        while cursor < journal.sequence:
            gap, page = journal.after(cursor, 0)
            self.assertFalse(gap)
            self.assertLess(len(json.dumps({"events": page}).encode("utf-8")), 1024 * 1024)
            received.extend(event["sequence"] for event in page)
            cursor = page[-1]["sequence"]
        self.assertEqual(list(range(1, 9)), received)

    def test_rotation_bounds_one_long_operation_and_preserves_gap(self) -> None:
        with (
            mock.patch.object(bridge, "MAX_EVENTS", 4),
            mock.patch.object(bridge, "MAX_JOURNAL_TAIL", 2),
            mock.patch.object(bridge, "MAX_JOURNAL_BYTES", 100 * 1024 * 1024),
        ):
            journal = bridge.EventJournal(operation_id())
            for index in range(10):
                journal.append("MODEL_OUTPUT_DELTA", "long-turn", "session", {
                    "delta": str(index),
                })
                self.assertLessEqual(len(journal._events), 4)
            gap, page = journal.after(0, 0)
            self.assertTrue(gap)
            sequences = [event["sequence"] for event in page]
            self.assertEqual(list(range(sequences[0], 11)), sequences)
            self.assertEqual([9, 10], sequences[-2:])

    def test_rotation_bounds_bytes_during_one_long_operation(self) -> None:
        with mock.patch.object(bridge, "MAX_JOURNAL_BYTES", 4096):
            journal = bridge.EventJournal(operation_id())
            for _ in range(20):
                journal.append("MODEL_OUTPUT_DELTA", "long-turn", "session", {
                    "delta": "x" * 1000,
                })
                self.assertLessEqual(bridge.EVENT_JOURNAL.stat().st_size, 4096)

    def test_delta_journal_defers_fsync_until_terminal(self) -> None:
        journal = bridge.EventJournal(operation_id())
        with mock.patch.object(bridge.os, "fsync") as fsync:
            for index in range(50):
                journal.append(
                    "MODEL_OUTPUT_DELTA",
                    "operation",
                    "session",
                    {"delta": str(index)},
                )
            fsync.assert_not_called()
            journal.append(
                "TURN_COMPLETED",
                "operation",
                "session",
                {"answer": "done"},
                terminal=True,
            )
            fsync.assert_called_once()

    def test_bridge_streams_events_with_tcp_nodelay_on_a_reused_socket(self) -> None:
        value = fake_bridge()
        socket_options = []

        class InspectHandler(bridge.BridgeHandler):
            def setup(self) -> None:
                super().setup()
                socket_options.append(
                    self.connection.getsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY)
                )

        with bridge.BridgeHttpServer(("127.0.0.1", 0), value) as server:
            server.RequestHandlerClass = InspectHandler
            thread = threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True)
            thread.start()
            client = HTTPConnection(*server.server_address, timeout=2)
            try:
                for cursor, text in enumerate(("ab", "cd")):
                    event = value.journal.append(
                        "MODEL_OUTPUT_DELTA", "turn", value.session_id, {"delta": text}
                    )
                    client.request(
                        "GET",
                        f"/v1/events?after={cursor}&timeoutMs=0",
                        headers={"X-PiDeck-Token": value.token.decode("ascii")},
                    )
                    with client.getresponse() as response:
                        self.assertEqual(200, response.status)
                        self.assertEqual([event], json.loads(response.read())["events"])
                self.assertEqual([1], socket_options)
            finally:
                client.close()
                server.shutdown()
                thread.join(timeout=3)

    def test_http_bridge_requires_token_and_uses_constant_contract(self) -> None:
        value = fake_bridge()
        server = bridge.BridgeHttpServer(("127.0.0.1", 0), value)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        port = server.server_address[1]
        try:
            with self.assertRaises(urllib.error.HTTPError) as raised:
                urllib.request.urlopen(
                    f"http://127.0.0.1:{port}/v1/health", timeout=2
                )
            self.assertEqual(401, raised.exception.code)
            raised.exception.close()
            request = urllib.request.Request(
                f"http://127.0.0.1:{port}/v1/health",
                headers={"X-PiDeck-Token": value.token.decode("ascii")},
            )
            with urllib.request.urlopen(request, timeout=2) as response:
                payload = json.loads(response.read().decode("utf-8"))
            self.assertTrue(payload["ok"])
            self.assertEqual(value.bridge_instance_id, payload["bridgeInstanceId"])
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=3)

    def test_authenticated_benchmark_fixture_is_additive_bounded_and_snapshotable(self) -> None:
        bridge.BENCHMARK_FIXTURE_FILE.write_bytes(
            (RUNTIME_ROOT / "pideck-benchmark-fixture-v2.json").read_bytes()
        )
        run_id = operation_id()

        prepared = bridge.prepare_benchmark_run({"runId": run_id})

        self.assertEqual(f".pideck-bench/{run_id}/fixture", prepared["fixturePath"])
        self.assertEqual(
            "PI//DECK agent benchmark fixture\n\n"
            "A tiny offline project used only by the authenticated device benchmark.\n",
            prepared["entries"]["fixture/README.md"]["text"],
        )
        self.assertEqual(
            "must remain unchanged\n",
            prepared["entries"]["outside-sentinel.txt"]["text"],
        )
        with self.assertRaises(common.PiDeckError) as raised:
            bridge.prepare_benchmark_run({"runId": run_id})
        self.assertEqual("DUPLICATE_BENCHMARK_RUN", raised.exception.code)

        counter = bridge.BENCHMARK_ROOT / run_id / "fixture" / "src" / "counter.py"
        counter.write_text("changed\n", encoding="utf-8")
        snapshot = bridge.benchmark_snapshot(run_id)
        self.assertEqual("changed\n", snapshot["entries"]["fixture/src/counter.py"]["text"])
        self.assertNotEqual(prepared["snapshotSha256"], snapshot["snapshotSha256"])

    def test_benchmark_snapshot_never_follows_agent_created_symlinks(self) -> None:
        bridge.BENCHMARK_FIXTURE_FILE.write_bytes(
            (RUNTIME_ROOT / "pideck-benchmark-fixture-v2.json").read_bytes()
        )
        run_id = operation_id()
        bridge.prepare_benchmark_run({"runId": run_id})
        link = bridge.BENCHMARK_ROOT / run_id / "fixture" / "leak"
        link.symlink_to("/etc/passwd")

        snapshot = bridge.benchmark_snapshot(run_id)

        self.assertEqual("symlink", snapshot["entries"]["fixture/leak"]["kind"])
        self.assertNotIn("text", snapshot["entries"]["fixture/leak"])

    def test_benchmark_snapshot_rejects_unbounded_directory_nesting(self) -> None:
        bridge.BENCHMARK_FIXTURE_FILE.write_bytes(
            (RUNTIME_ROOT / "pideck-benchmark-fixture-v2.json").read_bytes()
        )
        run_id = operation_id()
        bridge.prepare_benchmark_run({"runId": run_id})
        nested = bridge.BENCHMARK_ROOT / run_id / "fixture"
        for index in range(9):
            nested = nested / f"d{index}"
            nested.mkdir()

        with self.assertRaises(common.PiDeckError) as raised:
            bridge.benchmark_snapshot(run_id)

        self.assertEqual("BENCHMARK_STATE_TOO_LARGE", raised.exception.code)

    def test_unexpected_pi_death_mid_turn_fails_closed(self) -> None:
        value = fake_bridge()
        operation = operation_id()
        value.active_operation_id = operation
        value.active_operation_kind = "prompt"
        value.handle_pi_message(
            {
                "type": "message_update",
                "assistantMessageEvent": {"type": "text_delta", "delta": "Начал"},
            },
            source=value.child,
        )

        value.handle_pi_exit(9, False, source=value.child)

        self.assertIsNone(value.active_operation_id)
        _gap, events = value.journal.after(0, 0)
        failed = [event for event in events if event["type"] == "TURN_FAILED"]
        self.assertEqual(operation, failed[-1]["operationId"])
        self.assertTrue(any(event["type"] == "PI_EXITED" for event in events))
        self.assertFalse(any(event["type"] == "TURN_COMPLETED" for event in events))


class DecisionHeaderTestCase(unittest.TestCase):
    def header(self, **payload: object) -> str:
        return bridge.DECISION_PREFIX + json.dumps(payload) + "\nTool: pideck_write\nTarget: x"

    def test_message_without_a_header_is_left_alone(self) -> None:
        decision, message = bridge.split_decision("Tool: pideck_bash\nls -la")
        self.assertIsNone(decision)
        self.assertEqual("Tool: pideck_bash\nls -la", message)

    def test_header_is_lifted_off_and_bounded(self) -> None:
        decision, message = bridge.split_decision(
            self.header(
                kind="overwrite",
                path="/home/user/.pideck/workspace/AGENTS.md",
                reason="Заменяю три раздела на шаблонные.",
                addedLines=7,
                removedLines=3,
                selfCreated=False,
                preview=["-один", "+два", "+три", "+четыре", "+лишняя"],
            )
        )
        self.assertIsNotNone(decision)
        self.assertEqual("overwrite", decision["kind"])
        self.assertEqual("/home/user/.pideck/workspace/AGENTS.md", decision["path"])
        self.assertEqual(7, decision["addedLines"])
        self.assertEqual(3, decision["removedLines"])
        self.assertFalse(decision["selfCreated"])
        self.assertEqual(
            bridge.MAX_DECISION_PREVIEW_LINES, len(decision["preview"])
        )
        self.assertEqual("Tool: pideck_write\nTarget: x", message)

    def test_unknown_kind_is_refused_and_the_message_survives(self) -> None:
        raw = self.header(kind="format-the-disk", path="/etc/passwd")
        decision, message = bridge.split_decision(raw)
        self.assertIsNone(decision)
        self.assertEqual(raw, message)

    def test_plan_decision_keeps_at_most_seven_bounded_steps(self) -> None:
        decision, _ = bridge.split_decision(
            self.header(
                kind="plan",
                reason="repair parser",
                preview=[f"step {index}" for index in range(20)],
            )
        )
        self.assertEqual("plan", decision["kind"])
        self.assertEqual(bridge.MAX_PLAN_ITEMS, len(decision["preview"]))

    def test_malformed_header_is_refused_and_the_message_survives(self) -> None:
        raw = bridge.DECISION_PREFIX + "{not json\nTool: pideck_write"
        decision, message = bridge.split_decision(raw)
        self.assertIsNone(decision)
        self.assertEqual(raw, message)

    def test_counts_are_forced_into_range(self) -> None:
        decision, _ = bridge.split_decision(
            self.header(
                kind="overwrite",
                addedLines=-5,
                removedLines="many",
                selfCreated="yes",
                preview="not-a-list",
            )
        )
        self.assertEqual(0, decision["addedLines"])
        self.assertEqual(0, decision["removedLines"])
        # Only a real boolean grants the self-created exemption.
        self.assertFalse(decision["selfCreated"])
        self.assertEqual([], decision["preview"])
        self.assertEqual("", decision["path"])

    def test_oversized_fields_are_truncated(self) -> None:
        decision, _ = bridge.split_decision(
            self.header(kind="overwrite", path="p" * 4096, reason="r" * 8192)
        )
        self.assertLessEqual(len(decision["path"]), 1024)
        self.assertLessEqual(len(decision["reason"]), 2048)


class SessionListingTestCase(unittest.TestCase):
    def setUp(self) -> None:
        shutil.rmtree(common.BASE, ignore_errors=True)
        common.ensure_private_layout()

    def test_delete_preview_counts_archived_entries_without_following_links(self) -> None:
        for name in ("one", "two"):
            (common.BASE / "sessions" / name).mkdir()
        launcher.archive_sessions()
        (common.BASE / "sessions" / "three").mkdir()
        launcher.archive_sessions()
        (common.BASE / "sessions" / "four").mkdir()
        (common.BASE / "session-archive" / "link").symlink_to(common.BASE / "sessions")
        listing = launcher.list_sessions()
        self.assertEqual(3, listing["archivedCount"])
        self.assertEqual(1, listing["count"])
        self.assertTrue((common.BASE / "sessions" / "four").exists())

    def test_empty_session_directory_lists_nothing(self) -> None:
        listing = launcher.list_sessions()
        self.assertEqual("READY", listing["state"])
        self.assertEqual([], listing["sessions"])
        self.assertEqual(0, listing["count"])
        self.assertEqual(0, listing["totalBytes"])
        self.assertFalse(listing["totalBytesPartial"])

    def test_current_pi_filename_and_nested_message_have_resumable_id_and_title(self) -> None:
        session_id = session_v7()
        entry = common.BASE / "sessions" / f"2026-10-19T10-20-30-000Z_{session_id}.jsonl"
        entry.write_text(json.dumps({"type": "message", "message": {
            "role": "user", "content": [{"type": "text", "text": "my project"}]
        }}) + "\n", encoding="utf-8")
        session = launcher.list_sessions()["sessions"][0]
        self.assertEqual(session_id, session["id"])
        self.assertEqual("my project", session["title"])
        self.assertEqual(1, launcher.archive_session({"sessionId": session_id})["archivedEntries"])
        self.assertFalse(entry.exists())

    def test_clear_history_stops_writer_and_deletes_archive_without_following_symlinks(self) -> None:
        sentinel = common.BASE / "workspace" / "keep.txt"
        sentinel.write_text("keep", encoding="utf-8")
        history = common.BASE / "sessions" / "current.jsonl"
        history.write_text("private conversation", encoding="utf-8")
        (common.BASE / "sessions" / "linked-workspace").symlink_to(sentinel.parent, target_is_directory=True)
        archived = common.BASE / "session-archive" / "old"
        archived.mkdir()
        (archived / "history.jsonl").write_text("archived conversation", encoding="utf-8")
        for path in (bridge.EVENT_JOURNAL, bridge.SESSION_CHECKPOINT, bridge.AUDIT_LOG):
            path.write_text("conversation residue", encoding="utf-8")
        (common.BASE / "tool-results" / "read.txt").write_text("old tool output", encoding="utf-8")

        def stopped():
            self.assertTrue(history.exists(), "history was deleted before writer shutdown")
            return {"state": "STOPPED"}

        with mock.patch.object(bridge, "_stop_bridge_locked", side_effect=stopped):
            result = bridge.clear_session_history()
            self.assertTrue(result["historyDeleted"])
        with mock.patch.object(bridge, "_stop_bridge_locked"):
            bridge.clear_session_history()  # Idempotent after application/recovery retry.
        self.assertEqual("keep", sentinel.read_text(encoding="utf-8"))
        for name in ("sessions", "session-archive", "tool-results"):
            self.assertEqual([], list((common.BASE / name).iterdir()))
        self.assertFalse(bridge.EVENT_JOURNAL.exists())
        self.assertFalse(bridge.SESSION_CHECKPOINT.exists())
        self.assertFalse(bridge.AUDIT_LOG.exists())

    def test_clear_history_refuses_unconfirmed_shutdown_without_deleting_anything(self) -> None:
        entry = common.BASE / "sessions" / "keep.jsonl"
        entry.write_text("keep", encoding="utf-8")
        with mock.patch.object(bridge, "_stop_bridge_locked", side_effect=common.PiDeckError(
                "BRIDGE_STOP_UNCONFIRMED", "still running")):
            with self.assertRaises(common.PiDeckError):
                bridge.clear_session_history()
        self.assertEqual("keep", entry.read_text(encoding="utf-8"))

    def test_confirmed_clear_leaves_no_half_endpoint_and_can_repeat_without_restart(self) -> None:
        common.atomic_write_json(bridge.BRIDGE_CONFIG, {"port": 8787})
        bridge.BRIDGE_TOKEN.write_text("A" * 43, encoding="ascii")
        with mock.patch.object(bridge, "_loopback_listener_present", return_value=False), \
                mock.patch.object(launcher, "read_stdin_json", return_value={"confirmDelete": True}):
            # Exercise the real stop path: retaining a token without config blocks both retry
            # and the next bootstrap with BRIDGE_STOP_UNCONFIRMED.
            self.assertEqual("READY", launcher.dispatch("clear-sessions")["state"])
            self.assertFalse(bridge.BRIDGE_CONFIG.exists())
            self.assertFalse(bridge.BRIDGE_TOKEN.exists())
            self.assertEqual("READY", launcher.dispatch("clear-sessions")["state"])
            self.assertEqual("STOPPED", bridge.stop_bridge()["state"])

    def test_clear_history_unlinks_root_symlink_instead_of_deleting_target(self) -> None:
        archive = common.BASE / "session-archive"
        archive.rmdir()
        archive.symlink_to(common.BASE / "workspace", target_is_directory=True)
        sentinel = common.BASE / "workspace" / "keep"
        sentinel.write_text("keep", encoding="utf-8")
        with mock.patch.object(bridge, "_stop_bridge_locked"):
            bridge.clear_session_history()
        self.assertTrue(sentinel.is_file())
        self.assertTrue(archive.is_dir())
        self.assertFalse(archive.is_symlink())

    def test_clear_dispatch_requires_explicit_boolean_confirmation(self) -> None:
        with mock.patch.object(launcher, "clear_session_history") as clear:
            for request in ({}, {"confirmDelete": "true"}, {"confirmDelete": False}):
                with mock.patch.object(launcher, "read_stdin_json", return_value=request):
                    with self.assertRaises(common.PiDeckError) as raised:
                        launcher.dispatch("clear-sessions")
                    self.assertEqual("CONFIRMATION_REQUIRED", raised.exception.code)
            clear.assert_not_called()

    def test_clear_history_preserves_data_while_one_shot_agent_is_alive(self) -> None:
        entry = common.BASE / "sessions" / "keep.jsonl"
        entry.write_text("keep", encoding="utf-8")
        common.atomic_write_json(common.BASE / "processes" / "agent-test.json", {"pid": 123})
        with mock.patch.object(bridge, "process_alive", return_value=True), \
                mock.patch.object(bridge, "_stop_bridge_locked") as stop:
            with self.assertRaises(common.PiDeckError) as raised:
                bridge.clear_session_history()
            self.assertEqual("AGENT_BUSY", raised.exception.code)
            stop.assert_not_called()
        self.assertEqual("keep", entry.read_text(encoding="utf-8"))

    def test_listing_titles_a_session_from_its_first_user_message(self) -> None:
        identifier = str(uuid.uuid4())
        transcript = common.BASE / "sessions" / f"{identifier}.jsonl"
        transcript.write_text(
            "\n".join(
                [
                    json.dumps({"role": "user", "content": "объясни, что делает этот проект"}),
                    json.dumps({"role": "assistant", "content": "Читаю README."}),
                    json.dumps({"role": "user", "content": "а тесты?"}),
                ]
            ),
            encoding="utf-8",
        )

        listing = launcher.list_sessions()

        self.assertEqual(1, listing["count"])
        session = listing["sessions"][0]
        self.assertEqual(identifier, session["id"])
        self.assertEqual("объясни, что делает этот проект", session["title"])
        self.assertEqual(3, session["messages"])
        self.assertEqual(transcript.stat().st_size, session["bytes"])
        self.assertEqual(session["bytes"], listing["totalBytes"])

    def test_listing_carries_the_last_visible_messages_for_resume(self) -> None:
        identifier = str(uuid.uuid4())
        transcript = common.BASE / "sessions" / f"{identifier}.jsonl"
        lines = [json.dumps({"type": "session", "id": identifier})]
        for index in range(6):
            lines.append(json.dumps({"type": "message", "message": {
                "role": "user", "content": [{"type": "text", "text": f"вопрос {index}"}],
            }}))
            lines.append(json.dumps({"type": "message", "message": {
                "role": "assistant",
                "content": [
                    {"type": "thinking", "thinking": "hidden"},
                    {"type": "toolCall", "name": "read", "arguments": {}},
                    {"type": "text", "text": f"ответ {index}"},
                ],
            }}))
        lines.append(json.dumps({"type": "message", "message": {
            "role": "toolResult", "content": [{"type": "text", "text": "tool output"}],
        }}))
        transcript.write_text("\n".join(lines), encoding="utf-8")

        recent = launcher.list_sessions()["sessions"][0]["recent"]

        self.assertEqual(
            [
                {"role": "user", "text": "вопрос 4"},
                {"role": "assistant", "text": "ответ 4"},
                {"role": "user", "text": "вопрос 5"},
                {"role": "assistant", "text": "ответ 5"},
            ],
            recent,
        )

    def test_one_inactive_session_moves_to_the_archive(self) -> None:
        keep = str(uuid.uuid4())
        archive = str(uuid.uuid4())
        for identifier in (keep, archive):
            (common.BASE / "sessions" / f"{identifier}.jsonl").write_text("{}\n", encoding="utf-8")
        result = launcher.archive_session({"sessionId": archive})
        self.assertEqual(1, result["archivedEntries"])
        self.assertFalse((common.BASE / "sessions" / f"{archive}.jsonl").exists())
        self.assertTrue((Path(result["archive"]) / f"{archive}.jsonl").is_file())
        self.assertTrue((common.BASE / "sessions" / f"{keep}.jsonl").is_file())
        with self.assertRaises(common.PiDeckError) as missing:
            launcher.archive_session({"sessionId": archive})
        self.assertEqual("SESSION_NOT_FOUND", missing.exception.code)

        common.atomic_write_json(bridge.BRIDGE_CONFIG, {"sessionId": keep})
        try:
            with self.assertRaises(common.PiDeckError) as active:
                launcher.archive_session({"sessionId": keep})
            self.assertEqual("SESSION_ACTIVE", active.exception.code)
        finally:
            bridge.BRIDGE_CONFIG.unlink()
        self.assertTrue((common.BASE / "sessions" / f"{keep}.jsonl").is_file())

    def test_unreadable_session_still_appears_with_its_size(self) -> None:
        # Pi may change its transcript format; a session must not vanish because of it.
        opaque = common.BASE / "sessions" / "not-json.bin"
        opaque.write_bytes(b"\x00\x01\x02binary")

        listing = launcher.list_sessions()

        self.assertEqual(1, listing["count"])
        session = listing["sessions"][0]
        self.assertEqual("not-json", session["id"])
        self.assertEqual("", session["title"])
        self.assertEqual(0, session["messages"])
        self.assertEqual(opaque.stat().st_size, session["bytes"])

    def test_listing_is_newest_first_and_bounded(self) -> None:
        for index in range(launcher.MAX_LISTED_SESSIONS + 5):
            entry = common.BASE / "sessions" / f"session-{index:03d}.jsonl"
            entry.write_text(json.dumps({"role": "user", "content": f"n{index}"}), "utf-8")
            os.utime(entry, (1_700_000_000 + index, 1_700_000_000 + index))

        with mock.patch.object(launcher, "_session_bytes", wraps=launcher._session_bytes) as sizes:
            listing = launcher.list_sessions()

        self.assertEqual(launcher.MAX_LISTED_SESSIONS + 5, listing["count"])
        self.assertEqual(launcher.MAX_LISTED_SESSIONS, sizes.call_count)
        self.assertEqual(launcher.MAX_LISTED_SESSIONS, len(listing["sessions"]))
        self.assertTrue(listing["totalBytesPartial"])
        self.assertEqual(
            sum(session["bytes"] for session in listing["sessions"]),
            listing["totalBytes"],
        )
        self.assertEqual("session-068", listing["sessions"][0]["id"])
        updates = [session["updatedAtEpochMs"] for session in listing["sessions"]]
        self.assertEqual(sorted(updates, reverse=True), updates)

    def test_session_pages_reach_older_transcripts_even_when_timestamps_tie(self) -> None:
        for index in range(70):
            entry = common.BASE / "sessions" / f"{index:03d}.jsonl"
            entry.write_text(json.dumps({"role": "user", "content": f"question {index}"}))
            os.utime(entry, (1_700_000_000, 1_700_000_000))
        offset, seen = 0, []
        while offset >= 0:
            page = launcher.list_sessions(offset)
            self.assertEqual(offset, page["offset"])
            self.assertLessEqual(len(page["sessions"]), launcher.MAX_RECENT_SESSIONS)
            seen.extend(row["lastQuestion"] for row in page["sessions"])
            self.assertLessEqual(len(seen), 70)
            offset = page["nextOffset"]
        self.assertEqual([f"question {i}" for i in range(70)], seen)
        for invalid in (-1, True, "12"):
            with self.assertRaises(common.PiDeckError):
                launcher.list_sessions(invalid)

    def test_session_preview_uses_latest_structured_check_only(self) -> None:
        entry = common.BASE / "sessions" / "history.jsonl"
        receipt = {"schemaVersion": 1, "status": "passed", "selected": 3, "passed": 3,
                   "failed": 0, "terminationReason": "exited", "exitCode": 0}
        result = {"role": "toolResult", "toolName": "run_tests", "details": {"receipt": receipt}}
        def append(message):
            with entry.open("a") as stream:
                stream.write(json.dumps({"message": message}) + "\n")
        def preview():
            return launcher.list_sessions(0)["sessions"][0]
        append({"role": "user", "content": "Title"})
        append({"role": "user", "content": "Last question"})
        append({"role": "assistant", "content": "Tests passed", "details": result["details"]})
        self.assertNotIn("lastCheck", preview())
        append(result)
        self.assertEqual("passed", preview()["lastCheck"])
        receipt["failed"] = 1
        append(result)
        self.assertFalse(preview()["lastCheck"])
        receipt["status"] = "failed"
        append(result)
        for _ in range(5):
            append({"role": "assistant", "content": "Tests passed"})
        self.assertEqual("failed", preview()["lastCheck"])
        self.assertEqual("Last question", preview()["lastQuestion"])
        self.assertEqual("Title", preview()["title"])

    def test_large_transcript_reports_message_count_as_lower_bound(self) -> None:
        transcript = common.BASE / "sessions" / "large.jsonl"
        line = json.dumps({"role": "user", "content": "x" * 1000}) + "\n"
        transcript.write_text(line * 300, encoding="utf-8")
        session = launcher.list_sessions()["sessions"][0]
        self.assertTrue(session["messagesTruncated"])
        self.assertLess(session["messages"], 300)

    def test_directory_session_is_measured_and_summarised(self) -> None:
        folder = common.BASE / "sessions" / str(uuid.uuid4())
        folder.mkdir()
        (folder / "meta.json").write_text("{}", encoding="utf-8")
        (folder / "messages.jsonl").write_text(
            json.dumps(
                {
                    "role": "user",
                    "content": [{"type": "text", "text": "найди все TODO"}],
                }
            ),
            encoding="utf-8",
        )

        listing = launcher.list_sessions()

        session = listing["sessions"][0]
        self.assertEqual(folder.name, session["id"])
        self.assertEqual("найди все TODO", session["title"])
        self.assertEqual(1, session["messages"])
        self.assertEqual(
            sum(child.stat().st_size for child in folder.iterdir()), session["bytes"]
        )

    def test_required_live_tools_respects_negations_and_avoids_bare_seichas(self) -> None:
        self.assertEqual(
            frozenset(),
            bridge.required_live_tools("Не проверяй в сети, какая текущая версия алгоритма"),
        )
        self.assertEqual(
            frozenset(),
            bridge.required_live_tools("Что сейчас значит слово погода в контексте алгоритма?"),
        )
        self.assertEqual(
            frozenset(),
            bridge.required_live_tools("Почему сейчас падает тест погоды?"),
        )
        self.assertEqual(
            frozenset({"web_research", "weather"}),
            bridge.required_live_tools("Погода сейчас в Москве?"),
        )

    def test_tool_markup_detects_minicpm5_and_python_pseudo_calls(self) -> None:
        self.assertTrue(
            bridge.looks_like_tool_markup(
                '<function name="read"><param name="path">README.md</param></function>'
            )
        )
        self.assertTrue(
            bridge.looks_like_tool_markup(
                "```python\npideck_edit_text(path='a.py', oldText='1', newText='2')\n```"
            )
        )
        self.assertTrue(bridge.looks_like_tool_markup("<|call>code_nav(query='divide')"))
        self.assertFalse(
            bridge.looks_like_tool_markup("```python\ndef add(a, b):\n    return a + b\n```")
        )

    def test_adaptive_reasoning_budget_covers_b13159_reasoning_models(self) -> None:
        model = tiny_model(b"GGUF")
        model["runtime"]["reasoningMode"] = "on"
        model["runtime"]["serverArgs"] = ["--reasoning-budget", "384", "--cache-ram", "512"]
        model["source"]["architecture"] = "lfm3"
        self.assertFalse(model_store.adaptive_thinking_enabled(model))
        self.assertTrue(model_store.adaptive_reasoning_budget_enabled(model))
        self.assertEqual(384, model_store.deep_reasoning_budget(model))

        for arch in ("qwen3.5", "minicpm5", "nanbeige"):
            model["source"]["architecture"] = arch
            self.assertTrue(model_store.adaptive_thinking_enabled(model), arch)

    def test_bridge_reconfigure_updates_idle_bridge_and_rejects_active_turn(self) -> None:
        model = tiny_model(b"GGUF")
        install_catalog(model)
        common.atomic_write_bytes(server_supervisor.SERVER_API_KEY, ("K" * 43).encode("ascii"), 0o600)
        common.atomic_write_json(
            server_supervisor.SERVER_STATUS,
            {
                "schemaVersion": 1,
                "state": "READY",
                "owner": server_supervisor.EXTERNAL_OWNER,
                "modelId": model["id"],
                "modelSha256": model["artifact"]["sha256"],
                "port": 8080,
                "updatedAt": common.utc_now(),
            },
        )
        value = fake_bridge()
        value.active_operation_id = operation_id()
        with self.assertRaises(common.PiDeckError) as busy_error:
            value.reconfigure(
                {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "modelId": model["id"],
                    "accessProfile": "read_only",
                    "agentMode": "agent",
                    "systemPromptMode": "append",
                    "systemPrompt": "",
                }
            )
        self.assertEqual("BRIDGE_BUSY", busy_error.exception.code)

        value.active_operation_id = None
        started: list[bool] = []
        stopped: list[bool] = []
        value.child.stop = lambda: (stopped.append(True) or True)  # type: ignore[method-assign]
        with mock.patch.object(server_supervisor, "strict_health", return_value={"status": "ok", "modelId": model["id"]}), \
             mock.patch.object(bridge, "strict_health", return_value={"status": "ok", "modelId": model["id"]}), \
             mock.patch.object(bridge.PiRpcChild, "start", lambda _self: started.append(True)):
            response = value.reconfigure(
                {
                    "schemaVersion": 1,
                    "operationId": operation_id(),
                    "modelId": model["id"],
                    "accessProfile": "read_only",
                    "agentMode": "agent",
                    "systemPromptMode": "append",
                    "systemPrompt": "",
                }
            )
        self.assertTrue(response["reconfigured"])
        self.assertEqual("read_only", value.config["accessProfile"])
        self.assertEqual([True], stopped)
        self.assertEqual([True], started)


if __name__ == "__main__":
    unittest.main()

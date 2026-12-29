"""Command entry point installed into ~/.pideck/runtime."""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Any

from . import RUNTIME_CONTRACT_VERSION, RUNTIME_VERSION
from .bridge import (
    ADAPTIVE_THINKING_EXTENSION,
    BRIDGE_CONFIG,
    AGENT_BASE_PROMPT,
    CODE_NAV_EXTENSION,
    LOCAL_CACHE_EXTENSION,
    PLAN_LEDGER_EXTENSION,
    CONTEXT_GUARD_EXTENSION,
    HASHLINE_EXTENSION,
    RUN_TESTS_EXTENSION,
    SYNTAX_CHECK_EXTENSION,
    SYSTEM_PROMPT_EXTENSION,
    TEST_VERDICTS,
    TOOL_ROUTER_EXTENSION,
    WEB_TOOLS_EXTENSION,
    agent_base_prompt,
    autonomous_until_ms,
    bootstrap_bridge,
    clear_session_history,
    parse_system_prompt_request,
    persist_system_prompt,
    serve,
    stop_bridge,
    system_prompt_environment,
)
from .common import (
    BASE,
    PREFIX,
    PiDeckError,
    atomic_write_json,
    bounded_text,
    managed_environment,
    metadata_for_process,
    process_alive,
    read_json,
    read_stdin_json,
    require_session_id,
    require_string,
    require_uuid4,
    result_ok,
    run_cli,
    terminate_exact,
)
from .model_store import (
    adaptive_reasoning_budget_enabled,
    adaptive_thinking_enabled,
    cross_session_prefix,
    deep_reasoning_budget,
    ensure_pi_compaction_settings,
    install_private,
    model_by_id,
    pi_advertised_context_window,
    slot_snapshots,
    stable_tool_choice_prefix,
    verify_private,
)
from .server_supervisor import (
    PI_MODELS,
    adopt_external_server,
    read_server_status,
    server_daemon,
    start_server,
    stop_server,
)


def pi_thinking_level(model: dict[str, Any]) -> str:
    """Mirrors the managed server reasoning mode for one-shot Pi runs."""
    runtime = model.get("runtime") if isinstance(model, dict) else None
    return "low" if isinstance(runtime, dict) and runtime.get("reasoningMode") == "on" else "off"


def _profile_arguments(profile: str, agent_mode: str = "agent") -> list[str]:
    if agent_mode == "chat":
        return ["--no-tools"]
    if profile == "read_only":
        return [
            "--tools",
            "read,code_nav,web_research,weather,pideck_load_tools",
        ]
    if profile == "confirm_changes":
        return [
            "--no-builtin-tools",
            "--tools",
            "read,code_nav,web_research,weather,"
            "pideck_bash,pideck_edit,pideck_write,pideck_replace_lines,pideck_edit_text,"
            "pideck_load_tools",
            "--extension",
            str(BASE / "runtime" / "pideck-permission-gate.ts"),
        ]
    if profile == "autonomous":
        return [
            "--tools",
            "read,bash,edit,write,code_nav,web_research,weather,"
            "pideck_replace_lines,pideck_edit_text,run_tests,pideck_load_tools",
        ]
    raise PiDeckError("INVALID_PROFILE", "Unknown access profile")


def agent_once(request: dict[str, Any]) -> dict[str, Any]:
    operation_id = require_uuid4(request)
    model_id = require_string(request, "modelId", 128)
    profile = require_string(request, "accessProfile", 32)
    autonomous_until_ms(profile, request.get("autonomousUntilMs", 0))
    agent_mode = request.get("agentMode", "agent")
    if not isinstance(agent_mode, str) or agent_mode not in {"chat", "agent"}:
        raise PiDeckError("INVALID_AGENT_MODE", "Unknown agent mode")
    prompt = require_string(request, "prompt", 64 * 1024)
    system_prompt_path = (
        BASE / "processes" / f"agent-system-prompt-{operation_id}.txt"
    )
    system_prompt, system_prompt_content = parse_system_prompt_request(
        request, system_prompt_path
    )
    session_id = request.get("sessionId")
    if session_id is not None:
        require_session_id({"sessionId": session_id})
    model = model_by_id(model_id, request)
    if model["runtime"]["serverFlavor"] == "tarkh" and PI_MODELS.is_file():
        try:
            provider = read_json(PI_MODELS)["providers"]["pideck"]["models"][0]
            if provider["id"] != model_id or provider["contextWindow"] != pi_advertised_context_window(model):
                raise ValueError
        except (KeyError, IndexError, TypeError, ValueError) as error:
            raise PiDeckError("INVALID_CONTEXT", "Stale Tarkh profile") from error
    ensure_pi_compaction_settings(model)
    if model["runtime"]["serverFlavor"] != "tarkh" and not LOCAL_CACHE_EXTENSION.is_file():
        raise PiDeckError(
            "LOCAL_CACHE_EXTENSION_MISSING",
            "Local prompt-cache extension is not installed",
        )
    if not SYSTEM_PROMPT_EXTENSION.is_file():
        raise PiDeckError(
            "SYSTEM_PROMPT_EXTENSION_MISSING",
            "Managed system-prompt extension is not installed",
        )
    if not AGENT_BASE_PROMPT.is_file():
        raise PiDeckError(
            "AGENT_BASE_PROMPT_MISSING",
            "Compact managed agent base prompt is not installed",
        )
    if not CONTEXT_GUARD_EXTENSION.is_file():
        raise PiDeckError(
            "CONTEXT_GUARD_EXTENSION_MISSING",
            "Local context-guard extension is not installed",
        )
    if not HASHLINE_EXTENSION.is_file():
        raise PiDeckError(
            "HASHLINE_EXTENSION_MISSING",
            "Managed anchored-edit extension is not installed",
        )
    if not SYNTAX_CHECK_EXTENSION.is_file():
        raise PiDeckError(
            "SYNTAX_CHECK_EXTENSION_MISSING",
            "Managed syntax-check extension is not installed",
        )
    if not RUN_TESTS_EXTENSION.is_file():
        raise PiDeckError(
            "RUN_TESTS_EXTENSION_MISSING",
            "Managed run-tests extension is not installed",
        )
    if not ADAPTIVE_THINKING_EXTENSION.is_file():
        raise PiDeckError(
            "ADAPTIVE_THINKING_EXTENSION_MISSING",
            "Managed adaptive-thinking extension is not installed",
        )
    if not WEB_TOOLS_EXTENSION.is_file():
        raise PiDeckError(
            "WEB_TOOLS_EXTENSION_MISSING",
            "Managed web-tools extension is not installed",
        )
    if not CODE_NAV_EXTENSION.is_file():
        raise PiDeckError(
            "CODE_NAV_EXTENSION_MISSING",
            "Managed code-navigation extension is not installed",
        )
    if not TOOL_ROUTER_EXTENSION.is_file():
        raise PiDeckError(
            "TOOL_ROUTER_EXTENSION_MISSING",
            "Managed tool-router extension is not installed",
        )
    if not PLAN_LEDGER_EXTENSION.is_file():
        raise PiDeckError(
            "PLAN_LEDGER_EXTENSION_MISSING",
            "Managed plan-ledger extension is not installed",
        )

    arguments = [
        str(BASE / "runtime" / "bin" / "pi"),
        "--print",
        "--mode",
        "json",
        "--provider",
        "pideck",
        "--model",
        model_id,
        "--thinking",
        pi_thinking_level(model),
        "--system-prompt",
        agent_base_prompt(),
        "--session-dir",
        str(BASE / "sessions"),
        "--approve",
        "--offline",
        "--no-extensions", "--no-mcp",
        "--no-skills",
        "--no-prompt-templates",
        "--no-themes",
        "--extension",
        str(ADAPTIVE_THINKING_EXTENSION),
        "--extension",
        str(SYSTEM_PROMPT_EXTENSION),
        "--extension",
        str(HASHLINE_EXTENSION),
        "--extension",
        str(SYNTAX_CHECK_EXTENSION),
        "--extension",
        str(RUN_TESTS_EXTENSION),
        "--extension",
        str(CONTEXT_GUARD_EXTENSION),
        "--extension",
        str(WEB_TOOLS_EXTENSION),
        "--extension",
        str(CODE_NAV_EXTENSION),
        "--extension",
        str(TOOL_ROUTER_EXTENSION),
        "--extension",
        str(PLAN_LEDGER_EXTENSION),
    ]
    if model["runtime"]["serverFlavor"] != "tarkh":
        arguments.extend(["--extension", str(LOCAL_CACHE_EXTENSION)])
    persist_system_prompt(system_prompt_path, system_prompt_content)
    if session_id:
        arguments.extend(["--session-id", str(session_id)])
    arguments.extend(_profile_arguments(profile, agent_mode))
    environment = managed_environment(operation_id)
    environment["PI_CODING_AGENT_DIR"] = str(BASE / "pi")
    environment["PI_CODING_AGENT_SESSION_DIR"] = str(BASE / "sessions")
    environment["PIDECK_ACCESS_PROFILE"] = profile
    environment["PIDECK_AGENT_MODE"] = agent_mode
    environment["PIDECK_REAL_CONTEXT_WINDOW"] = str(model["runtime"]["recommendedContext"])
    environment["PIDECK_ADAPTIVE_THINKING"] = (
        "1" if adaptive_thinking_enabled(model) else "0"
    )
    environment["PIDECK_ADAPTIVE_REASONING_BUDGET"] = (
        "1" if adaptive_reasoning_budget_enabled(model) else "0"
    )
    environment["PIDECK_DEEP_REASONING_BUDGET"] = str(deep_reasoning_budget(model))
    environment["PIDECK_STABLE_TOOL_CHOICE_PREFIX"] = (
        "1" if stable_tool_choice_prefix(model) else "0"
    )
    environment["PIDECK_CROSS_SESSION_PREFIX"] = (
        "1" if cross_session_prefix(model) else "0"
    )
    # The app starts that server with --slot-save-path; snapshots are keyed by the exact GGUF.
    environment["PIDECK_SLOT_SNAPSHOTS"] = "1" if slot_snapshots(model) else "0"
    environment["PIDECK_MODEL_SHA256"] = str(model["artifact"]["sha256"])
    environment["PIDECK_HASHLINE_APPROVAL"] = (
        "none" if profile == "autonomous" else "required"
    )
    environment.update(system_prompt_environment(system_prompt, system_prompt_path))
    try:
        process = subprocess.Popen(
            arguments,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=environment,
            cwd=BASE / "workspace",
            start_new_session=True,
            close_fds=True,
        )
    except Exception:
        system_prompt_path.unlink(missing_ok=True)
        raise
    metadata_path = BASE / "processes" / f"agent-{operation_id}.json"
    metadata = metadata_for_process(
        process,
        arguments,
        operation_id,
        "pi",
        {
            "modelId": model_id,
            "accessProfile": profile,
            "agentMode": agent_mode,
            "systemPromptMode": system_prompt["systemPromptMode"],
            "systemPromptSha256": system_prompt["systemPromptSha256"],
            "systemPromptBytes": system_prompt["systemPromptBytes"],
        },
    )
    atomic_write_json(metadata_path, metadata)
    try:
        stdout, stderr = process.communicate(
            input=prompt.encode("utf-8"), timeout=int(request.get("timeoutSeconds", 2700))
        )
    except subprocess.TimeoutExpired:
        terminate_exact(metadata)
        raise PiDeckError("AGENT_TIMEOUT", "Agent turn exceeded its configured timeout")
    finally:
        system_prompt_path.unlink(missing_ok=True)
        if not process_alive(metadata):
            metadata_path.unlink(missing_ok=True)
    return {
        "state": "COMPLETED" if process.returncode == 0 else "FAILED",
        "exitCode": process.returncode,
        "stdout": bounded_text(stdout.decode("utf-8", "replace"), 256 * 1024),
        "stderr": bounded_text(stderr.decode("utf-8", "replace"), 64 * 1024),
    }


def abort_agent(request: dict[str, Any]) -> dict[str, Any]:
    target = require_uuid4(request, "targetOperationId")
    metadata_path = BASE / "processes" / f"agent-{target}.json"
    if not metadata_path.is_file():
        return {"state": "NOT_RUNNING", "targetOperationId": target}
    metadata = read_json(metadata_path)
    if metadata.get("operationId") != target:
        raise PiDeckError("IDENTITY_MISMATCH", "Agent metadata belongs to another operation")
    if not process_alive(metadata):
        return {"state": "NOT_RUNNING", "targetOperationId": target}
    if not terminate_exact(metadata):
        raise PiDeckError("ABORT_UNCONFIRMED", "Target process group did not stop")
    metadata_path.unlink(missing_ok=True)
    return {"state": "ABORTED", "targetOperationId": target}


def archive_sessions() -> dict[str, Any]:
    source = BASE / "sessions"
    archive = BASE / "session-archive" / (
        time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:12]
    )
    moved = 0
    if source.is_dir():
        entries = [entry for entry in source.iterdir()]
        if entries:
            archive.mkdir(parents=True, exist_ok=False)
            os.chmod(archive, 0o700)
            for entry in entries:
                entry.rename(archive / entry.name)
                moved += 1
    return {"state": "READY", "archivedEntries": moved, "archive": str(archive) if moved else None}


MAX_LISTED_SESSIONS = 64
MAX_SESSION_SCAN_BYTES = 256 * 1024
RUNTIME_PACKAGE_NAMES = (
    "bash", "curl", "git", "jq", "libicu", "nodejs", "npm", "procps", "python", "ripgrep",
    "termux-api", "termux-exec",
)


def parse_resolved_packages(output: str) -> dict[str, str]:
    """Parse only the runtime packages PI//DECK itself requests from Termux."""
    allowed = set(RUNTIME_PACKAGE_NAMES)
    result: dict[str, str] = {}
    for raw_line in output.splitlines():
        name, separator, version = raw_line.strip().partition("=")
        if (
            separator
            and name in allowed
            and 0 < len(version) <= 128
            and re.fullmatch(r"[A-Za-z0-9.+:~_-]+", version) is not None
        ):
            result[name] = version
    return dict(sorted(result.items()))


def resolved_runtime_packages() -> dict[str, str]:
    try:
        result = subprocess.run(
            [
                str(PREFIX / "bin" / "dpkg-query"),
                "-W",
                "-f=${Package}=${Version}\\n",
                *RUNTIME_PACKAGE_NAMES,
            ],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=10,
            check=False,
            env=managed_environment(str(uuid.uuid4())),
        )
    except (OSError, subprocess.TimeoutExpired):
        return {}
    return parse_resolved_packages(result.stdout)


def _session_transcript(entry: Path) -> Path | None:
    """The file a session's messages live in, whether the session is a file or a directory."""
    if entry.is_file():
        return entry
    if not entry.is_dir():
        return None
    candidates = [child for child in entry.iterdir() if child.is_file()]
    if not candidates:
        return None
    return max(candidates, key=lambda child: child.stat().st_size)


def _session_summary(entry: Path) -> tuple[str, int, bool]:
    """First user message and a bounded message count with an explicit lower-bound flag."""
    transcript = _session_transcript(entry)
    if transcript is None:
        return "", 0, False
    title = ""
    messages = 0
    truncated = False
    try:
        with transcript.open("rb") as handle:
            content = handle.read(MAX_SESSION_SCAN_BYTES + 1)
            truncated = len(content) > MAX_SESSION_SCAN_BYTES
            if truncated:
                content = content[:content.rfind(b"\n") + 1]
            for line in content.decode("utf-8", errors="replace").splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    value = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if not isinstance(value, dict):
                    continue
                role, text = _message_role_and_text(value)
                if not role:
                    continue
                messages += 1
                if title or role != "user":
                    continue
                if text:
                    title = bounded_text(text, 160)
    except OSError:
        return title, messages, truncated
    return title, messages, truncated


def _session_bytes(entry: Path) -> int:
    if entry.is_file():
        return entry.stat().st_size
    total = 0
    for child in entry.rglob("*"):
        if child.is_file():
            total += child.stat().st_size
    return total


MAX_RECENT_SESSIONS = 12
MAX_RECENT_MESSAGES = 4
MAX_RECENT_SCAN_BYTES = 128 * 1024
MAX_RECENT_MESSAGE_CHARS = 1024


def _message_role_and_text(value: dict[str, Any]) -> tuple[str | None, str]:
    """Role and visible text of one Pi transcript line; tool calls and thinking are skipped."""
    message = value.get("message") if isinstance(value.get("message"), dict) else value
    role = message.get("role")
    content = message.get("content")
    if isinstance(content, list):
        text = "\n".join(
            part.get("text", "")
            for part in content
            if isinstance(part, dict) and part.get("type") == "text"
            and isinstance(part.get("text"), str)
        )
    elif isinstance(content, str):
        text = content
    else:
        text = ""
    return (role if isinstance(role, str) else None), text.strip()


def _session_check(message: dict[str, Any]) -> str:
    """Historical receipt, never an assertion about the current workspace."""
    details = message.get("details")
    r = details.get("receipt") if isinstance(details, dict) else None
    if not isinstance(r, dict) or r.get("schemaVersion") != 1:
        return ""
    status = r.get("status")
    if not isinstance(status, str) or status not in TEST_VERDICTS:
        return ""
    if status == "passed" and not (
        not message.get("isError") and r.get("terminationReason") == "exited"
        and all(type(r.get(k)) is int for k in ("passed", "selected", "failed", "exitCode"))
        and 0 < r["passed"] <= r["selected"] and r["failed"] == r["exitCode"] == 0
    ):
        return ""
    return status


def _session_recent(entry: Path, preview: dict[str, str]) -> list[dict[str, str]]:
    """The last few user/assistant texts, read from the transcript tail only.

    A resumed session shows them in the console, so switching back to an old conversation does
    not leave the user facing an empty screen while Pi holds the history.
    """
    transcript = _session_transcript(entry)
    if transcript is None:
        return []
    try:
        with transcript.open("rb") as handle:
            size = handle.seek(0, os.SEEK_END)
            start = max(0, size - MAX_RECENT_SCAN_BYTES)
            handle.seek(start)
            content = handle.read(MAX_RECENT_SCAN_BYTES)
    except OSError:
        return []
    if start > 0:
        content = content[content.find(b"\n") + 1:]
    recent: list[dict[str, str]] = []
    for line in content.decode("utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            value = json.loads(line)
        except json.JSONDecodeError:
            continue
        if not isinstance(value, dict):
            continue
        role, text = _message_role_and_text(value)
        if role == "user":
            preview["lastQuestion"] = bounded_text(text, 160)
        if role == "toolResult":
            message = value.get("message") if isinstance(value.get("message"), dict) else value
            if message.get("toolName") == "run_tests":
                preview["lastCheck"] = _session_check(message)
        if role in {"user", "assistant"} and text:
            recent.append({"role": role, "text": bounded_text(text, MAX_RECENT_MESSAGE_CHARS)})
    return recent[-MAX_RECENT_MESSAGES:]


def _session_id(entry: Path) -> str:
    name = entry.stem if entry.is_file() else entry.name
    # Pi 0.82 writes timestamp_UUID.jsonl, while older installations used UUID.jsonl.
    candidate = name.rsplit("_", 1)[-1]
    try:
        return require_session_id({"sessionId": candidate})
    except PiDeckError:
        return name


def archive_session(request: dict[str, Any]) -> dict[str, Any]:
    """Moves one inactive session into the archive; nothing is deleted."""
    session_id = require_session_id(request)
    source = BASE / "sessions"
    if BRIDGE_CONFIG.is_file():
        try:
            if read_json(BRIDGE_CONFIG).get("sessionId") == session_id:
                raise PiDeckError("SESSION_ACTIVE", "The active Pi session cannot be archived")
        except PiDeckError as error:
            if error.code == "SESSION_ACTIVE":
                raise
    matches = [
        entry for entry in (source.iterdir() if source.is_dir() else [])
        if _session_id(entry) == session_id
    ]
    if not matches:
        raise PiDeckError("SESSION_NOT_FOUND", "No saved session has this id")
    archive = BASE / "session-archive" / (
        time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:12]
    )
    archive.mkdir(parents=True, exist_ok=False)
    os.chmod(archive, 0o700)
    for entry in matches:
        entry.rename(archive / entry.name)
    return {"state": "READY", "archivedEntries": len(matches), "archive": str(archive)}


def _archived_session_count() -> int:
    # An archive batch is a directory containing the moved session entries.
    # Never walk links or open archived transcripts during a list operation.
    archive = BASE / "session-archive"
    try:
        if archive.is_symlink():
            return -1
        if not archive.exists():
            return 0
        return sum(1 for batch in archive.iterdir() if not batch.is_symlink() and batch.is_dir()
                   for _ in batch.iterdir())
    except OSError:
        return -1


def list_sessions(offset: int | None = None) -> dict[str, Any]:
    """Newest first. Old clients without a cursor get the original bounded list."""
    limit = MAX_LISTED_SESSIONS if offset is None else MAX_RECENT_SESSIONS
    if offset is None:
        offset = 0
    if type(offset) is not int or offset < 0:
        raise PiDeckError("MALFORMED_REQUEST", "Invalid session offset")
    source = BASE / "sessions"
    if not source.is_dir():
        return {
            "state": "READY", "sessions": [], "count": 0, "archivedCount": _archived_session_count(),
            "totalBytes": 0, "totalBytesPartial": False,
        }

    entries = []
    for entry in source.iterdir():
        try:
            entries.append((entry, entry.stat().st_mtime))
        except OSError:
            continue
    entries.sort(key=lambda item: (-item[1], item[0].name))
    newest = entries[offset:offset + limit]
    sessions = []
    total_bytes = 0
    total_bytes_partial = len(entries) > len(newest)
    for entry, modified in newest:
        try:
            size = _session_bytes(entry)
        except OSError:
            total_bytes_partial = True
            continue
        total_bytes += size
        title, messages, messages_truncated = _session_summary(entry)
        preview: dict[str, str] = {}
        recent = _session_recent(entry, preview) if len(sessions) < MAX_RECENT_SESSIONS else []
        sessions.append(
            {
                "id": _session_id(entry),
                "title": title,
                "messages": messages,
                "messagesTruncated": messages_truncated,
                "bytes": size,
                "updatedAtEpochMs": int(modified * 1000),
                "recent": recent,
                **preview,
            }
        )
    return {
        "state": "READY",
        "sessions": sessions,
        "offset": offset,
        "nextOffset": offset + limit if offset + limit < len(entries) else -1,
        "count": len(entries),
        "archivedCount": _archived_session_count(),
        "totalBytes": total_bytes,
        "totalBytesPartial": total_bytes_partial,
    }


PI_PACKAGE_NAME = "@earendil-works/pi-coding-agent"
_PACKAGE_VERSION = re.compile(r"\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?")


def installed_pi_version(binary: Path) -> str | None:
    """Reads the linked Pi version from its package manifest.

    `pi --version` starts Node and loads the whole CLI module graph, which is the slowest step
    of the launch probe on a phone. The installer already ran the binary before linking it, so
    the probe only needs to know which verified package the link points at.
    """
    try:
        entry = binary.resolve(strict=True)
    except (OSError, RuntimeError):
        return None
    if not entry.is_file():
        return None
    for parent in entry.parents:
        manifest = parent / "package.json"
        if manifest.is_file():
            try:
                raw = manifest.read_bytes()
                if len(raw) > 256 * 1024:
                    return None
                data = json.loads(raw.decode("utf-8"))
            except (OSError, UnicodeError, ValueError):
                return None
            version = data.get("version") if isinstance(data, dict) else None
            if (
                data.get("name") != PI_PACKAGE_NAME
                or not isinstance(version, str)
                or _PACKAGE_VERSION.fullmatch(version) is None
            ):
                return None
            return version
        if parent.name == "node_modules":
            return None
    return None


def probe() -> dict[str, Any]:
    def version(arguments: list[str]) -> str | None:
        try:
            result = subprocess.run(
                arguments,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=10,
                check=False,
                env=managed_environment(str(uuid.uuid4())),
            )
            return bounded_text(result.stdout.strip(), 2048) if result.returncode == 0 else None
        except (OSError, subprocess.TimeoutExpired):
            return None

    layout_ready = all(
        path.exists()
        for path in (
            BASE / "runtime" / "models-v2.json",
            BASE / "runtime" / "compatibility.json",
            LOCAL_CACHE_EXTENSION,
            ADAPTIVE_THINKING_EXTENSION,
            SYSTEM_PROMPT_EXTENSION,
            HASHLINE_EXTENSION,
            SYNTAX_CHECK_EXTENSION,
            RUN_TESTS_EXTENSION,
            CONTEXT_GUARD_EXTENSION,
            WEB_TOOLS_EXTENSION,
            TOOL_ROUTER_EXTENSION,
            PLAN_LEDGER_EXTENSION,
            BASE / "runtime" / "pideck-permission-gate.ts",
            BASE / "workspace",
            BASE / "sessions",
            BASE / "pi",
        )
    )
    pi_binary = BASE / "runtime" / "bin" / "pi"
    pi_version = installed_pi_version(pi_binary) or version([str(pi_binary), "--version"])
    node_version = version([str(PREFIX / "bin" / "node"), "--version"])
    python_version = version([sys.executable, "--version"])
    # Inference is owned by the Android foreground service. The exact native
    # artifacts are verified against native-runtime.json by the APK build; the
    # Termux runtime only needs the pinned build identifier for its provider
    # contract and must not depend on a second llama-cpp package.
    llama_executable_version = None
    llama_package_version = None
    llama_version = None
    compatibility: dict[str, Any] = {}
    try:
        compatibility = read_json(BASE / "runtime" / "compatibility.json")
        expected_pi = str(compatibility["pi"]["version"])
        minimum_node = str(compatibility["node"]["minimumVersion"])
        minimum_llama = str(compatibility["llamaCpp"]["minimumVersion"])
        maximum_llama = str(compatibility["llamaCpp"]["maximumTestedVersion"])
        if (
            compatibility["llamaCpp"].get("owner") != "android-native"
            or minimum_llama != maximum_llama
        ):
            raise PiDeckError(
                "INVALID_COMPATIBILITY",
                "Native llama.cpp ownership/build range is not exact",
            )
        llama_version = minimum_llama
        pi_exact = pi_version == expected_pi
        node_supported = _semver_at_least(node_version, minimum_node)
        llama_supported = _llama_in_range(
            llama_version, minimum_llama, maximum_llama
        )
    except (KeyError, TypeError, ValueError, PiDeckError):
        pi_exact = False
        node_supported = False
        llama_supported = False
    versions_compatible = pi_exact and node_supported and llama_supported
    return {
        "state": (
            "READY"
            if layout_ready and versions_compatible
            else "INCOMPATIBLE"
            if layout_ready
            else "INCOMPLETE"
        ),
        "runtimeVersion": RUNTIME_VERSION,
        "runtimeContractVersion": RUNTIME_CONTRACT_VERSION,
        "piVersion": pi_version,
        "nodeVersion": node_version,
        "pythonVersion": python_version,
        "llamaVersion": llama_version,
        "llamaExecutableVersion": llama_executable_version,
        "llamaPackageVersion": llama_package_version,
        "layoutReady": layout_ready,
        "versionsCompatible": versions_compatible,
        "compatibility": {
            "piExact": pi_exact,
            "nodeSupported": node_supported,
            "llamaSupported": llama_supported,
        },
        "termuxPackages": resolved_runtime_packages(),
        "server": read_server_status(),
    }


def _semver_at_least(actual: str | None, minimum: str) -> bool:
    def components(value: str | None) -> tuple[int, int, int] | None:
        if not isinstance(value, str):
            return None
        match = re.search(r"(?:^|\D)(\d+)\.(\d+)\.(\d+)(?:\D|$)", value)
        if match is None:
            return None
        return tuple(int(match.group(index)) for index in range(1, 4))

    parsed_actual = components(actual)
    parsed_minimum = components(minimum)
    return (
        parsed_actual is not None
        and parsed_minimum is not None
        and parsed_actual >= parsed_minimum
    )


def _llama_in_range(
    actual: str | None, minimum: str, maximum: str
) -> bool:
    parsed = _llama_build(actual)
    lower = _llama_build(minimum)
    upper = _llama_build(maximum)
    return (
        parsed is not None
        and lower is not None
        and upper is not None
        and lower <= parsed <= upper
    )


def _resolved_llama_version(
    executable_version: str | None, package_version: str | None
) -> str | None:
    if _llama_build(executable_version) is not None:
        return executable_version
    if (
        isinstance(executable_version, str)
        and executable_version.strip()
        and _llama_build(package_version) is not None
    ):
        return package_version
    return executable_version


def _llama_build(value: str | None) -> int | None:
    if not isinstance(value, str):
        return None
    for pattern in (
        r"\bb(\d{4,})\b",
        r"\bbuild[\s:]+(\d{4,})\b",
        r"\bversion[\s:]+(\d{4,})\b",
    ):
        match = re.search(pattern, value, re.IGNORECASE)
        if match is not None:
            build = int(match.group(1))
            # Zero is the sentinel emitted by builds without version metadata.
            return build if build > 0 else None
    return None


def reconcile() -> dict[str, Any]:
    active_agents: list[dict[str, Any]] = []
    for path in (BASE / "processes").glob("agent-*.json"):
        try:
            metadata = read_json(path)
        except PiDeckError:
            continue
        if process_alive(metadata):
            active_agents.append(
                {
                    "operationId": metadata.get("operationId"),
                    "pid": metadata.get("pid"),
                }
            )
    return {
        "state": "READY",
        "activeAgents": active_agents,
        "server": read_server_status(),
    }


def dispatch(command: str) -> dict[str, Any]:
    if command == "probe":
        return result_ok(**probe())
    if command == "install-model":
        request = read_stdin_json()
        return result_ok(
            **install_private(
                require_string(request, "modelId", 128),
                require_string(request, "sourcePath", 16 * 1024),
            )
        )
    if command == "verify-model":
        request = read_stdin_json()
        return result_ok(**verify_private(require_string(request, "modelId", 128)))
    if command == "server-start":
        return result_ok(**start_server(read_stdin_json()))
    if command == "server-adopt":
        return result_ok(**adopt_external_server(read_stdin_json()))
    if command == "server-adopt-and-bridge":
        request = read_stdin_json()
        server_payload = request.get("server")
        bridge_payload = request.get("bridge")
        if not isinstance(server_payload, dict) or not isinstance(bridge_payload, dict):
            raise PiDeckError(
                "MALFORMED_REQUEST",
                "server-adopt-and-bridge requires server and bridge objects",
            )
        adopted = adopt_external_server(server_payload, bridge_payload)
        bridged = bootstrap_bridge(bridge_payload)
        return result_ok(server=adopted, **bridged)
    if command == "server-stop":
        return result_ok(**stop_server())
    if command == "server-status":
        return result_ok(**read_server_status())
    if command == "bridge-start":
        return result_ok(**bootstrap_bridge(read_stdin_json()))
    if command == "bridge-stop":
        return result_ok(**stop_bridge())
    if command == "agent-once":
        return result_ok(**agent_once(read_stdin_json(MAX_PROMPT_INPUT)))
    if command == "abort-agent":
        return result_ok(**abort_agent(read_stdin_json()))
    if command == "archive-sessions":
        return result_ok(**archive_sessions())
    if command == "clear-sessions":
        request = read_stdin_json()
        if request.get("confirmDelete") is not True:
            raise PiDeckError("CONFIRMATION_REQUIRED", "Permanent history deletion requires confirmation")
        return result_ok(**clear_session_history())
    if command == "list-sessions":
        # Keep the original CLI invocation with an empty stdin working.
        raw = b"" if os.isatty(0) else sys.stdin.buffer.read(1025)
        try:
            request = json.loads(raw) if raw.strip() else {}
        except (ValueError, UnicodeError):
            request = None
        if len(raw) > 1024 or not isinstance(request, dict):
            raise PiDeckError("MALFORMED_REQUEST", "Invalid session page")
        return result_ok(**list_sessions(request.get("offset")))
    if command == "archive-session":
        return result_ok(**archive_session(read_stdin_json()))
    if command == "reconcile":
        return result_ok(**reconcile())
    raise PiDeckError("UNKNOWN_COMMAND", f"Unknown runtime command: {command}")


MAX_PROMPT_INPUT = 96 * 1024


def main() -> None:
    if len(sys.argv) < 2:
        run_cli(lambda: dispatch(""))
        return
    command = sys.argv[1]
    if command == "server-daemon":
        if len(sys.argv) != 3:
            raise SystemExit(64)
        raise SystemExit(server_daemon(Path(sys.argv[2])))
    if command == "bridge-daemon":
        if len(sys.argv) != 3:
            raise SystemExit(64)
        raise SystemExit(serve(Path(sys.argv[2])))
    run_cli(lambda: dispatch(command))


if __name__ == "__main__":
    main()

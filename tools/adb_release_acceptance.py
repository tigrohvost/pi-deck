#!/usr/bin/env python3
"""Exact-APK PI//DECK acceptance using only release-visible UI and ADB facts."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable


class AcceptanceError(RuntimeError):
    pass


UUID_PATTERN = re.compile(
    r"\b[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\b",
    re.IGNORECASE,
)
READY_LABELS = ("Готово отвечать", "Ready ·")
CONSOLE_TAB = ("Консоль", "Console")
CORE_TAB = ("Ядро", "Core")
SEND_DESCRIPTION = ("Отправить сообщение", "Send message")
DEVICE_LOGCAT_TIME_PATTERN = re.compile(r"\A\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(4 * 1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_bounds(value: str) -> tuple[int, int, int, int] | None:
    match = re.fullmatch(r"\[(\d+),(\d+)]\[(\d+),(\d+)]", value or "")
    if match is None:
        return None
    bounds = tuple(int(part) for part in match.groups())
    if bounds[2] <= bounds[0] or bounds[3] <= bounds[1]:
        return None
    return bounds  # type: ignore[return-value]


def ui_nodes(xml: str) -> list[dict[str, str]]:
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as error:
        raise AcceptanceError("uiautomator returned malformed XML") from error
    return [dict(node.attrib) for node in root.iter("node")]


def find_node(
    xml: str,
    *,
    texts: Iterable[str] = (),
    descriptions: Iterable[str] = (),
    class_suffix: str | None = None,
    contains: bool = False,
) -> dict[str, str] | None:
    expected_texts = tuple(texts)
    expected_descriptions = tuple(descriptions)
    for node in ui_nodes(xml):
        if class_suffix and not node.get("class", "").endswith(class_suffix):
            continue
        values = []
        if expected_texts:
            values.append((node.get("text", ""), expected_texts))
        if expected_descriptions:
            values.append((node.get("content-desc", ""), expected_descriptions))
        if not values:
            return node
        for actual, expected in values:
            if any((needle in actual) if contains else (needle == actual) for needle in expected):
                return node
    return None


def text_present(xml: str, needles: Iterable[str]) -> bool:
    values = tuple(needle.casefold() for needle in needles)
    return any(
        any(needle in (node.get("text", "") + " " + node.get("content-desc", "")).casefold()
            for needle in values)
        for node in ui_nodes(xml)
    )


def matching_text(xml: str, pattern: re.Pattern[str]) -> str | None:
    for node in ui_nodes(xml):
        for value in (node.get("text", ""), node.get("content-desc", "")):
            match = pattern.search(value)
            if match is not None:
                return match.group(0)
    return None


def prompt_editor(xml: str) -> dict[str, str] | None:
    # Sessions now has its own EditText. Never type a test prompt into the search field.
    if find_node(xml, descriptions=SEND_DESCRIPTION) is None:
        return None
    return find_node(xml, class_suffix="EditText")


def terminal_text_present(xml: str, needles: Iterable[str]) -> bool:
    return text_present(xml, needles) and text_present(xml, READY_LABELS)


def non_editor_text_count(xml: str, needle: str) -> int:
    expected = needle.casefold()
    return sum(
        1
        for node in ui_nodes(xml)
        if not node.get("class", "").endswith("EditText")
        and expected in (node.get("text", "") + " " + node.get("content-desc", "")).casefold()
    )


def resolve_serial(devices_output: str, requested: str | None) -> str:
    ready = []
    for line in devices_output.splitlines()[1:]:
        columns = line.split()
        if len(columns) >= 2 and columns[1] == "device":
            ready.append(columns[0])
    if requested:
        if requested not in ready:
            raise AcceptanceError(f"ADB device is not ready: {requested}")
        return requested
    if len(ready) != 1:
        raise AcceptanceError("Specify --serial unless exactly one ADB device is ready")
    return ready[0]


def remote_apk_path(pm_output: str) -> str:
    paths = [line.removeprefix("package:").strip() for line in pm_output.splitlines()
             if line.startswith("package:")]
    if len(paths) != 1 or not paths[0].startswith("/data/app/"):
        raise AcceptanceError("Installed package does not have one canonical base APK")
    return paths[0]


def keyguard_showing(policy_output: str) -> bool:
    match = re.search(r"^\s*showing=(true|false)\s*$", policy_output, re.MULTILINE)
    return match is not None and match.group(1) == "true"


def logcat_start_time(device_time_output: str) -> str:
    """Return a validated logcat -T value without clearing the shared device buffer."""
    value = device_time_output.strip()
    if DEVICE_LOGCAT_TIME_PATTERN.fullmatch(value) is None:
        raise AcceptanceError("Device did not return a usable logcat start time")
    return value.replace("T", " ") + ".000"


class Adb:
    def __init__(self, executable: str, serial: str):
        self.executable = executable
        self.serial = serial

    def run(
        self,
        *arguments: str,
        timeout: float = 60,
        check: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        result = subprocess.run(
            [self.executable, "-s", self.serial, *arguments],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=timeout,
            check=False,
        )
        if check and result.returncode != 0:
            message = (result.stderr or result.stdout).strip()
            raise AcceptanceError(f"adb {' '.join(arguments[:2])} failed: {message[:500]}")
        return result

    def shell(self, *arguments: str, timeout: float = 60) -> str:
        return self.run("shell", *arguments, timeout=timeout).stdout.replace("\r", "")

    def dump_ui(self) -> str:
        remote = "/sdcard/pideck-release-acceptance.xml"
        self.shell("uiautomator", "dump", remote, timeout=20)
        xml = self.run("exec-out", "cat", remote, timeout=20).stdout
        if "<hierarchy" not in xml:
            raise AcceptanceError("uiautomator hierarchy is unavailable")
        return xml[xml.index("<hierarchy"):]

    def tap(self, node: dict[str, str]) -> None:
        bounds = parse_bounds(node.get("bounds", ""))
        if bounds is None:
            raise AcceptanceError("UI target has no usable bounds")
        self.shell("input", "tap", str((bounds[0] + bounds[2]) // 2),
                   str((bounds[1] + bounds[3]) // 2))

    def wait_ui(
        self,
        predicate: Callable[[str], bool],
        timeout: float,
        label: str,
        interval: float = 1.0,
    ) -> str:
        deadline = time.monotonic() + timeout
        last_error = ""
        while time.monotonic() < deadline:
            try:
                xml = self.dump_ui()
                if predicate(xml):
                    return xml
            except (AcceptanceError, subprocess.TimeoutExpired) as error:
                last_error = str(error)
            time.sleep(interval)
        suffix = f" ({last_error})" if last_error else ""
        raise AcceptanceError(f"Timed out waiting for {label}{suffix}")


def wait_stable_prompt_ready(
    adb: Adb,
    timeout: float,
    *,
    stable_samples: int = 4,
    interval: float = 1.0,
) -> str:
    """Avoid submitting during the brief READY edge before idle compaction starts."""
    deadline = time.monotonic() + timeout
    stable = 0
    last_xml = ""
    while time.monotonic() < deadline:
        last_xml = adb.dump_ui()
        if text_present(last_xml, READY_LABELS) and prompt_editor(last_xml) is not None:
            stable += 1
            if stable >= stable_samples:
                return last_xml
        else:
            stable = 0
        time.sleep(interval)
    raise AcceptanceError("Timed out waiting for stable READY prompt input")


def android_tool(name: str) -> str | None:
    direct = shutil.which(name)
    if direct:
        return direct
    roots = [os.environ.get("ANDROID_SDK_ROOT"), os.environ.get("ANDROID_HOME")]
    roots.extend([str(Path.home() / "Android" / "Sdk")])
    candidates: list[Path] = []
    for raw_root in roots:
        if not raw_root:
            continue
        directory = Path(raw_root) / "build-tools"
        if directory.is_dir():
            candidates.extend(directory.glob(f"*/{name}"))
    return str(sorted(candidates)[-1]) if candidates else None


def apk_metadata(apk: Path) -> dict[str, object]:
    result: dict[str, object] = {"sha256": sha256_file(apk), "bytes": apk.stat().st_size}
    aapt = android_tool("aapt")
    if aapt:
        output = subprocess.run(
            [aapt, "dump", "badging", str(apk)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=30,
            check=False,
        ).stdout
        package = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", output)
        if package:
            result.update({
                "applicationId": package.group(1),
                "versionCode": int(package.group(2)),
                "versionName": package.group(3),
            })
    signer = android_tool("apksigner")
    if signer:
        output = subprocess.run(
            [signer, "verify", "--print-certs", str(apk)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=30,
            check=False,
        )
        if output.returncode != 0:
            raise AcceptanceError("APK signature verification failed")
        match = re.search(r"Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)", output.stdout)
        if match:
            result["signerSha256"] = match.group(1).lower()
    return result


def named_node(xml: str, names: Iterable[str]) -> dict[str, str] | None:
    expected = tuple(names)
    node = find_node(xml, texts=expected) or find_node(xml, descriptions=expected)
    if node is None:
        folded = {name.casefold() for name in expected}
        node = next(
            (
                candidate
                for candidate in ui_nodes(xml)
                if candidate.get("text", "").casefold() in folded
                or candidate.get("content-desc", "").casefold() in folded
            ),
            None,
        )
    return node


def click_named(adb: Adb, xml: str, names: Iterable[str]) -> None:
    expected = tuple(names)
    node = named_node(xml, expected)
    if node is None:
        raise AcceptanceError(f"UI control is not visible: {', '.join(expected)}")
    adb.tap(node)


def submit_prompt(
    adb: Adb,
    prompt: str,
    *,
    marker: str | None = None,
    acknowledgement_timeout: float = 120,
    confirm_submission: bool = True,
) -> None:
    xml = adb.dump_ui()
    submission_marker = marker or prompt[:48]
    existing_bubbles = non_editor_text_count(xml, submission_marker)
    editor = prompt_editor(xml)
    if editor is None:
        raise AcceptanceError("Prompt editor is not visible")
    adb.tap(editor)
    adb.shell(
        "input", "keycombination", "KEYCODE_CTRL_LEFT", "KEYCODE_A", timeout=10
    )
    adb.shell("input", "keyevent", "KEYCODE_DEL", timeout=10)
    encoded = prompt.replace("%", "%25").replace(" ", "%s")
    # `adb shell` joins its remaining argv into a remote shell command. Quote the
    # encoded text so punctuation in an acceptance prompt cannot become syntax.
    adb.shell("input", "text", shlex.quote(encoded), timeout=30)
    xml = adb.dump_ui()
    send = find_node(
        xml,
        descriptions=SEND_DESCRIPTION,
    )
    if send is None:
        raise AcceptanceError("Send control is not enabled after text input")
    adb.tap(send)
    if not confirm_submission:
        return
    adb.wait_ui(
        lambda value: non_editor_text_count(value, submission_marker) > existing_bubbles,
        acknowledgement_timeout,
        "submitted prompt bubble",
        interval=0.5,
    )


def scroll_until(adb: Adb, labels: Iterable[str], attempts: int = 8) -> str:
    for _ in range(attempts):
        xml = adb.dump_ui()
        if text_present(xml, labels):
            return xml
        adb.shell("input", "swipe", "540", "1750", "540", "650", "350")
        time.sleep(0.4)
    raise AcceptanceError(f"Could not reveal UI row: {', '.join(labels)}")


def open_operation_diagnostics(adb: Adb) -> None:
    """Verify the displayed profile without choosing one. Expand Maintenance only if closed."""
    profile = scroll_until(adb, ("С подтверждением", "Confirm changes"), attempts=16)
    summaries = ("Доступ, С подтверждением,", "Access, Confirm changes,")
    if not any(n.get("content-desc", "").startswith(summaries) for n in ui_nodes(profile)):
        # The old layout and the expanded access section show the raw selected profile.
        if find_node(profile, texts=("CONFIRM CHANGES",)) is None:
            raise AcceptanceError("Could not confirm the active access profile")
    labels = ("Диагностика операций", "Operation diagnostics")
    collapsed = ("Обслуживание, свернуто, развернуть", "Maintenance, collapsed, expand")
    xml = scroll_until(adb, collapsed + labels)
    header = find_node(xml, descriptions=collapsed)
    if header is not None:
        adb.tap(header)
        xml = scroll_until(adb, labels)
    action = named_node(xml, labels)
    if action is None:
        # The accessible button may replace its text children with title + subtitle.
        action = next((node for node in ui_nodes(xml)
                       if node.get("clickable") == "true"
                       and node.get("content-desc", "").partition(", ")[0] in labels), None)
    if action is None:
        raise AcceptanceError("Operation diagnostics control is not visible")
    adb.tap(action)


def reveal_resumed_answer(adb: Adb, marker: str, timeout: float) -> str:
    """Scroll toward older transcript rows until one marked exact-answer turn is visible."""
    deadline = time.monotonic() + timeout
    for _ in range(24):
        if time.monotonic() >= deadline:
            break
        xml = adb.dump_ui()
        if terminal_text_present(xml, ("PIDECK_OK",)) and text_present(xml, (marker,)):
            return xml
        adb.shell("input", "swipe", "540", "700", "540", "1550", "350")
        time.sleep(0.4)
    raise AcceptanceError("Timed out revealing the marked resumed PIDECK_OK turn")


def reveal_prompt_editor(adb: Adb, timeout: float) -> str:
    """Return from transcript evidence to the live composer without a coordinate tap."""
    deadline = time.monotonic() + timeout
    for _ in range(24):
        if time.monotonic() >= deadline:
            break
        xml = adb.dump_ui()
        if prompt_editor(xml) is not None:
            return xml
        adb.shell("input", "swipe", "540", "1650", "540", "650", "350")
        time.sleep(0.4)
    raise AcceptanceError("Timed out returning to the prompt editor")


def wait_ready_with_safe_bootstrap(adb: Adb, timeout: float) -> str:
    """Complete only idempotent upgrade/start actions; never chooses or downloads a model."""
    deadline = time.monotonic() + timeout
    clicked: set[str] = set()
    while time.monotonic() < deadline:
        xml = adb.dump_ui()
        if text_present(xml, READY_LABELS) and prompt_editor(xml) is not None:
            return xml
        if "CONSOLE" not in clicked and named_node(xml, CONSOLE_TAB) is not None:
            print("[acceptance] navigate to CONSOLE", file=sys.stderr, flush=True)
            click_named(adb, xml, CONSOLE_TAB)
            clicked.add("CONSOLE")
            time.sleep(0.5)
            continue
        safe_actions = (
            ("INSTALL_CORE", ("INSTALL CORE", "УСТАНОВИТЬ")),
            (
                "START_LOCAL_AI",
                ("IGNITE LLM", "START AND CONTINUE", "ЗАПУСТИТЬ И ПРОДОЛЖИТЬ"),
            ),
            ("CONNECT_BRIDGE", ("START BRIDGE", "CONTINUE", "ПРОДОЛЖИТЬ")),
        )
        for action, labels in safe_actions:
            if action in clicked:
                continue
            node = named_node(xml, labels)
            if node is None:
                continue
            print(
                f"[acceptance] safe boot action: {action}",
                file=sys.stderr,
                flush=True,
            )
            adb.tap(node)
            clicked.add(action)
            break
        time.sleep(1.0)
    raise AcceptanceError("Timed out waiting for READY UI after safe bootstrap")


def safe_process_facts(ps_output: str) -> list[dict[str, object]]:
    facts = []
    for line in ps_output.splitlines()[1:]:
        columns = line.split(None, 1)
        if len(columns) != 2:
            continue
        pid, name = columns
        if pid.isdigit() and (
            "pideck" in name.lower() or "llama" in name.lower() or name == "com.termux"
        ):
            facts.append({"pid": int(pid), "name": name[:128]})
    return facts[:32]


def memory_facts(output: str) -> dict[str, int]:
    result: dict[str, int] = {}
    for key, pattern in {
        "totalPssKb": r"TOTAL PSS:\s*(\d+)",
        "totalRssKb": r"TOTAL RSS:\s*(\d+)",
    }.items():
        match = re.search(pattern, output)
        if match:
            result[key] = int(match.group(1))
    return result


def run_acceptance(arguments: argparse.Namespace) -> dict[str, object]:
    apk = arguments.apk.resolve()
    if not apk.is_file():
        raise AcceptanceError(f"APK does not exist: {apk}")
    adb_executable = shutil.which(arguments.adb)
    if adb_executable is None:
        raise AcceptanceError(f"ADB executable not found: {arguments.adb}")
    devices = subprocess.run(
        [adb_executable, "devices", "-l"],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=20, check=True,
    ).stdout
    serial = resolve_serial(devices, arguments.serial)
    adb = Adb(adb_executable, serial)
    local = apk_metadata(apk)
    report: dict[str, object] = {
        "schemaVersion": 1,
        "startedAt": datetime.now(timezone.utc).isoformat(),
        "status": "RUNNING",
        "apk": local,
        "device": {
            "serial": serial,
            "manufacturer": adb.shell("getprop", "ro.product.manufacturer").strip(),
            "model": adb.shell("getprop", "ro.product.model").strip(),
            "sdk": int(adb.shell("getprop", "ro.build.version.sdk").strip()),
        },
        "checks": {},
    }
    checks = report["checks"]
    assert isinstance(checks, dict)

    if not arguments.skip_install:
        print("[acceptance] installing exact APK with data preservation", file=sys.stderr, flush=True)
        installed = adb.run("install", "-r", str(apk), timeout=300)
        if "Success" not in installed.stdout:
            raise AcceptanceError("adb install -r did not report Success")
        checks["installPreservedData"] = True

    package = arguments.package
    path = remote_apk_path(adb.shell("pm", "path", package))
    remote_hash_output = adb.shell("sha256sum", path, timeout=120).strip().split()
    if not remote_hash_output or not re.fullmatch(r"[0-9a-f]{64}", remote_hash_output[0]):
        raise AcceptanceError("Could not hash installed base APK")
    remote_hash = remote_hash_output[0]
    checks["installedApkSha256"] = remote_hash
    checks["exactApkBytes"] = remote_hash == local["sha256"]
    if remote_hash != local["sha256"]:
        raise AcceptanceError("Installed APK bytes differ from the requested artifact")
    package_dump = adb.shell("dumpsys", "package", package, timeout=60)
    installed_version_name = re.search(r"versionName=([^\s]+)", package_dump)
    installed_version_code = re.search(r"versionCode=(\d+)", package_dump)
    report["installedPackage"] = {
        "versionName": installed_version_name.group(1) if installed_version_name else None,
        "versionCode": int(installed_version_code.group(1)) if installed_version_code else None,
    }

    print("[acceptance] cold-launch sampling boot UI", file=sys.stderr, flush=True)
    log_window_start = logcat_start_time(
        adb.shell("date", "+%m-%dT%H:%M:%S", timeout=20)
    )
    adb.shell("am", "force-stop", package)
    adb.shell("am", "start", "-W", "-n", f"{package}/.MainActivity", timeout=60)
    false_link_seen = False
    samples = 0
    sample_deadline = time.monotonic() + arguments.boot_sample_seconds
    while time.monotonic() < sample_deadline:
        xml = adb.dump_ui()
        samples += 1
        false_link_seen = false_link_seen or text_present(
            xml, ("СВЯЖИТЕ TERMUX С ДЕКОЙ", "LINK TERMUX TO THE DECK")
        )
        if text_present(xml, ("Готово отвечать", "Ready ·")):
            break
        time.sleep(0.4)
    checks["bootUiSamples"] = samples
    checks["falseLinkCardSeen"] = false_link_seen
    if arguments.expect_linked and false_link_seen:
        raise AcceptanceError("Linked upgrade flashed the LINK TERMUX repair card")

    ready_xml = wait_ready_with_safe_bootstrap(adb, arguments.ready_timeout)
    checks["readyUi"] = True
    wait_stable_prompt_ready(adb, arguments.ready_timeout)
    acceptance_nonce = datetime.now(timezone.utc).strftime("%H%M%S%f")
    if arguments.resume_answer_marker:
        if re.fullmatch(r"PIDECKANSWER\d{12,20}", arguments.resume_answer_marker) is None:
            raise AcceptanceError("Resume answer marker has an invalid format")
        print("[acceptance] resume visible exact-answer turn", file=sys.stderr, flush=True)
        reveal_resumed_answer(adb, arguments.resume_answer_marker, arguments.turn_timeout)
        reveal_prompt_editor(adb, arguments.turn_timeout)
        checks["promptAnswerResumed"] = True
    else:
        print("[acceptance] exact-answer turn", file=sys.stderr, flush=True)
        answer_marker = f"PIDECKANSWER{acceptance_nonce}"
        submit_prompt(
            adb,
            f"Acceptance request {answer_marker}. Reply with exactly these 9 ASCII "
            "characters and nothing else: PIDECK_OK. Do not add spaces, quotes, or punctuation.",
            marker=answer_marker,
            acknowledgement_timeout=arguments.turn_timeout,
        )
        adb.wait_ui(
            lambda value: terminal_text_present(value, ("PIDECK_OK",)),
            arguments.turn_timeout,
            "terminal PIDECK_OK answer",
        )
        checks["promptAnswerResumed"] = False
    checks["promptAnswer"] = "PIDECK_OK"
    wait_stable_prompt_ready(adb, arguments.turn_timeout)

    print("[acceptance] real shell-tool turn", file=sys.stderr, flush=True)
    tool_marker = f"PIDECKTOOL{acceptance_nonce}"
    submit_prompt(
        adb,
        f"Acceptance request {tool_marker}. You must call the pideck_bash tool exactly once "
        "with this command: "
        "awk NR==1 /proc/sys/kernel/random/uuid . "
        "Reply only with the UUID returned by the tool. "
        "Never infer or invent it.",
        marker=tool_marker,
        acknowledgement_timeout=arguments.turn_timeout,
        confirm_submission=False,
    )
    approval_xml = adb.wait_ui(
        lambda value: text_present(value, ("Разрешить один раз", "Allow once")),
        arguments.turn_timeout,
        "one-time Android approval",
    )
    click_named(adb, approval_xml, ("Разрешить один раз", "Allow once"))
    tool_result_xml = adb.wait_ui(
        lambda value: matching_text(value, UUID_PATTERN) is not None
        and text_present(value, READY_LABELS),
        arguments.turn_timeout,
        "kernel random UUID result",
    )
    if matching_text(tool_result_xml, UUID_PATTERN) is None:
        raise AcceptanceError("Tool result was not a UUID")
    checks["toolResult"] = "kernel-random-uuid"
    checks["oneTimeApproval"] = True
    wait_stable_prompt_ready(adb, arguments.turn_timeout)

    # The deck keeps its tab bar above the IME. Pressing BACK unconditionally after a completed
    # turn can therefore leave the application when the keyboard has already closed itself.
    core_xml = adb.dump_ui()
    click_named(adb, core_xml, CORE_TAB)
    open_operation_diagnostics(adb)
    checks["confirmChangesDefault"] = True
    operations_xml = adb.wait_ui(
        lambda value: text_present(value, ("AGENT_TURN · COMPLETED",)),
        20,
        "release operation diagnostics",
    )
    operation_text = "\n".join(node.get("text", "") for node in ui_nodes(operations_xml))
    checks["completedAgentTurnsVisible"] = operation_text.count("AGENT_TURN · COMPLETED")
    if checks["completedAgentTurnsVisible"] < 2:
        raise AcceptanceError("Release diagnostics did not expose both completed turns")
    adb.shell("input", "keyevent", "KEYCODE_BACK")

    print("[acceptance] background/resume lifecycle", file=sys.stderr, flush=True)
    pid_before = adb.shell("pidof", package).strip()
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(arguments.background_seconds)
    pid_background = adb.shell("pidof", package).strip()
    adb.shell("am", "start", "-W", "-n", f"{package}/.MainActivity", timeout=60)
    wait_ready_with_safe_bootstrap(adb, arguments.ready_timeout)
    checks["backgroundProcessSurvived"] = bool(pid_before and pid_background)
    checks["readyAfterBackground"] = True

    if arguments.screen_cycle:
        print("[acceptance] screen sleep/wake lifecycle", file=sys.stderr, flush=True)
        adb.shell("input", "keyevent", "KEYCODE_SLEEP")
        time.sleep(arguments.background_seconds)
        checks["pidWhileScreenOff"] = bool(adb.shell("pidof", package).strip())
        adb.shell("input", "keyevent", "KEYCODE_WAKEUP")
        adb.shell("wm", "dismiss-keyguard", timeout=20)
        needs_manual_unlock = keyguard_showing(
            adb.shell("dumpsys", "window", "policy", timeout=30)
        )
        checks["manualUnlockRequired"] = needs_manual_unlock
        if needs_manual_unlock:
            print(
                "[acceptance] secure keyguard: unlock the phone to continue",
                file=sys.stderr,
                flush=True,
            )
            unlock_deadline = time.monotonic() + arguments.ready_timeout
            while time.monotonic() < unlock_deadline:
                if not keyguard_showing(
                    adb.shell("dumpsys", "window", "policy", timeout=30)
                ):
                    break
                time.sleep(1.0)
            else:
                raise AcceptanceError("Secure keyguard was not unlocked")
        adb.shell("am", "start", "-W", "-n", f"{package}/.MainActivity", timeout=60)
        wait_ready_with_safe_bootstrap(adb, arguments.ready_timeout)
        checks["readyAfterScreenCycle"] = True

    window = adb.shell("dumpsys", "window", "windows")
    checks["topActivity"] = package in window and "MainActivity" in window
    report["processes"] = safe_process_facts(adb.shell("ps", "-A", "-o", "PID,NAME"))
    report["memory"] = memory_facts(adb.shell("dumpsys", "meminfo", package, timeout=90))
    logs = adb.run(
        "logcat", "-d", "-T", log_window_start, timeout=60
    ).stdout
    checks["fatalExceptionCount"] = sum(
        1 for line in logs.splitlines()
        if package in line and ("FATAL EXCEPTION" in line or "Fatal signal" in line)
    )
    checks["lowMemoryKillCount"] = sum(
        1 for line in logs.splitlines()
        if package in line and ("lowmemorykiller" in line.lower() or "lmkd" in line.lower())
    )
    if checks["fatalExceptionCount"] or checks["lowMemoryKillCount"]:
        raise AcceptanceError("Crash or LMK evidence was observed")
    report["status"] = "PASS"
    report["finishedAt"] = datetime.now(timezone.utc).isoformat()
    return report


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--serial")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--package", default="dev.pideck.app")
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--skip-install", action="store_true")
    parser.add_argument("--no-expect-linked", dest="expect_linked", action="store_false")
    parser.set_defaults(expect_linked=True)
    parser.add_argument("--screen-cycle", action="store_true")
    parser.add_argument("--boot-sample-seconds", type=float, default=15.0)
    parser.add_argument("--background-seconds", type=float, default=8.0)
    parser.add_argument("--ready-timeout", type=float, default=360.0)
    parser.add_argument("--turn-timeout", type=float, default=900.0)
    parser.add_argument("--resume-answer-marker")
    return parser.parse_args()


def main() -> int:
    arguments = parse_args()
    arguments.report.parent.mkdir(parents=True, exist_ok=True)
    try:
        report = run_acceptance(arguments)
    except Exception as error:
        report = {
            "schemaVersion": 1,
            "status": "FAIL",
            "finishedAt": datetime.now(timezone.utc).isoformat(),
            "errorType": type(error).__name__,
            "error": str(error)[:1000],
        }
        arguments.report.write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(f"[acceptance] FAIL: {error}", file=sys.stderr)
        return 1
    arguments.report.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(f"[acceptance] PASS: {arguments.report}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

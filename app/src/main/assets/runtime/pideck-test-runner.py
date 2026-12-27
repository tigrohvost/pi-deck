"""Private structured result channel for run_tests; stdout is never a verdict."""
import inspect
import json
import os
from pathlib import Path
import runpy
import sys
import traceback
import unittest

result = {"runner": "pytest", "version": None, "selected": None,
          "passed": 0, "failed": 0, "skipped": 0, "status": "infra_error"}


def _is_sync_unittest_case(value: object) -> bool:
    if not inspect.isclass(value) or not issubclass(value, unittest.TestCase):
        return False
    if value is unittest.TestCase:
        return False
    async_base = getattr(unittest, "IsolatedAsyncioTestCase", None)
    if async_base is not None and issubclass(value, async_base):
        return False
    if getattr(value, "pytestmark", None):
        return False
    for attr_name in dir(value):
        if not attr_name.startswith("test"):
            continue
        method = getattr(value, attr_name, None)
        if not callable(method):
            continue
        if (inspect.iscoroutinefunction(method) or inspect.isgeneratorfunction(method)
                or inspect.isasyncgenfunction(method) or getattr(method, "pytestmark", None)):
            return False
    return True


def fallback(target: Path, expression: str) -> int:
    result.update(runner="zero-fixture", version=sys.version.split()[0], status="unsupported")
    if expression:
        print("offline zero-fixture fallback does not implement pytest -k expressions")
        return 2
    files = []
    for path in ([target] if target.is_file() else target.rglob("test_*.py")):
        files.append(path)
        if len(files) > 200:
            print("offline fallback supports at most 200 files; suite was not checked")
            return 2
    root = Path.cwd().resolve()
    tests = []
    unittest_cases = []
    for file in sorted(files):
        if not file.resolve().is_relative_to(root):
            print("test file resolves outside workspace")
            return 2
        if any((parent / "conftest.py").exists()
               for parent in [file.parent, *file.parents]
               if parent == root or parent.is_relative_to(root)):
            print("conftest.py requires pytest; offline fallback is unsupported")
            return 2
        namespace = runpy.run_path(str(file))
        for name, value in sorted(namespace.items()):
            if name == "pytestmark":
                print("test classes and pytest marks require pytest")
                return 2
            if inspect.isclass(value) and issubclass(value, unittest.TestCase):
                if value is unittest.TestCase:
                    continue
                if not _is_sync_unittest_case(value):
                    print(f"{file.name}:{name}: unsupported async/marked unittest class")
                    return 2
                unittest_cases.append(value)
                continue
            if name.startswith("Test") and inspect.isclass(value):
                print("test classes and pytest marks require pytest")
                return 2
            if not name.startswith("test_") or not callable(value):
                continue
            if (not inspect.isfunction(value) or inspect.signature(value).parameters
                    or inspect.iscoroutinefunction(value) or inspect.isgeneratorfunction(value)
                    or inspect.isasyncgenfunction(value) or getattr(value, "pytestmark", None)
                    or hasattr(value, "__wrapped__")):
                print(f"{file.name}:{name}: unsupported offline test semantics")
                return 2
            tests.append((file, name, value))
    suite = unittest.TestSuite()
    if unittest_cases:
        loader = unittest.defaultTestLoader
        for case_cls in unittest_cases:
            suite.addTests(loader.loadTestsFromTestCase(case_cls))
    total_selected = len(tests) + suite.countTestCases()
    result["selected"] = total_selected
    if total_selected == 0:
        result["status"] = "no_tests"
        print("no tests ran in offline zero-fixture fallback")
        return 5
    for file, name, function in tests:
        try:
            returned = function()
            if (inspect.isawaitable(returned) or inspect.isgenerator(returned)
                    or inspect.isasyncgen(returned)):
                if inspect.iscoroutine(returned) or inspect.isgenerator(returned):
                    returned.close()
                print(f"{file.name}:{name}: unsupported awaitable/generator result")
                return 2
        except Exception:
            result.update(status="failed", failed=result["failed"] + 1)
            traceback.print_exc()
            print(f"1 failed, {result['passed']} passed in offline zero-fixture fallback")
            return 1
        result["passed"] += 1
    if suite.countTestCases() > 0:
        runner = unittest.TextTestRunner(stream=sys.stdout, verbosity=1, failfast=True)
        outcome = runner.run(suite)
        case_failed = len(outcome.failures) + len(outcome.errors)
        case_skipped = len(outcome.skipped)
        case_passed = max(0, outcome.testsRun - case_failed - case_skipped)
        result["passed"] += case_passed
        result["failed"] += case_failed
        result["skipped"] += case_skipped
        if case_failed > 0 or not outcome.wasSuccessful():
            result["status"] = "failed"
            return 1
    if result["passed"] == 0:
        result["status"] = "no_tests"
        return 5
    result["status"] = "passed"
    print(f"{result['passed']} passed in offline zero-fixture fallback")
    return 0


def add_project_path(target: Path, root: Path) -> None:
    # A workspace can contain several projects, each with its own tests/ and src/.
    # Prefer the tested project over a same-named package at workspace level.
    current = target if target.is_dir() else target.parent
    while current != root and current.is_relative_to(root):
        if current.name in ("tests", "test"):
            project = current.parent
            if project != root and ((project / "src").is_dir() or (project / "pyproject.toml").is_file()):
                sys.path.insert(0, str(project))
            break
        current = current.parent


def main() -> int:
    target = Path(sys.argv[1]).resolve()
    expression = sys.argv[2]
    root = Path.cwd().resolve()
    if not target.is_relative_to(root) or not target.exists():
        print("test target must exist inside the workspace")
        return 2
    sys.path.insert(0, str(root))
    try:
        import pytest
    except ModuleNotFoundError as error:
        if error.name != "pytest":
            raise
        add_project_path(target, root)
        return fallback(target, expression)
    add_project_path(target, root)
    result["version"] = pytest.__version__
    errors = []

    class ReceiptPlugin:
        def pytest_collection_finish(self, session):
            result["selected"] = len(session.items)

        def pytest_runtest_logreport(self, report):
            if report.skipped:
                result["skipped"] += 1
            elif report.failed:
                result["failed"] += 1
                if report.when != "call":
                    errors.append(report.when)
            elif report.when == "call" and report.passed:
                result["passed"] += 1

    arguments = ["-x", "-q", "--tb=short", "-p", "no:cacheprovider", str(target)]
    if expression:
        arguments.extend(["-k", expression])
    code = int(pytest.main(arguments, plugins=[ReceiptPlugin()]))
    if code == 0 and result["selected"] and result["passed"] and not result["failed"]:
        result["status"] = "passed"
    elif code == 5 or (code == 0 and not result["passed"]):
        result["status"] = "no_tests"
    elif code == 1 and result["failed"] and not errors:
        result["status"] = "failed"
    else:
        result["status"] = "infra_error"
    return code


exit_code = 2
try:
    exit_code = main()
except BaseException:
    result["status"] = "infra_error"
    traceback.print_exc()
finally:
    os.write(3, (json.dumps(result) + "\n").encode())
raise SystemExit(exit_code)

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

RUNTIME = Path(__file__).resolve().parents[2] / "app/src/main/assets/runtime"


class NestedTestProject(unittest.TestCase):
    def test_nested_target_keeps_project_imports_and_real_verdict(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            files = json.loads((RUNTIME / "pideck-benchmark-fixture-v2.json").read_text())["files"]
            for name in ("src/__init__.py", "src/counter.py", "tests/test_counter.py"):
                destination = root / "demo" / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_text(files[name])
            # A workspace package with the same name must not satisfy these tests.
            (root / "src").mkdir()
            (root / "src/__init__.py").write_text("raise AssertionError('wrong source')\n")
            source = root / "demo/src/counter.py"
            for expected in ("failed", "passed"):
                for options in ([], ["-S"]):
                    with self.subTest(expected=expected, options=options):
                        proc = subprocess.run(
                            ["sh", "-c", 'exec "$@" 3>receipt.json', "run", sys.executable, *options,
                             str(RUNTIME / "pideck-test-runner.py"), "demo/tests/test_counter.py", ""],
                            cwd=temp, capture_output=True, text=True, timeout=20,
                            env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1", PYTEST_DISABLE_PLUGIN_AUTOLOAD="1"))
                        receipt = json.loads((root / "receipt.json").read_text())
                        self.assertEqual(receipt["status"], expected, proc.stdout + proc.stderr)
                        self.assertEqual(receipt["selected"], 1)
                        self.assertEqual(receipt[expected], 1)
                        self.assertEqual(proc.returncode, int(expected == "failed"))
                source.write_text(source.read_text().replace("+= 2", "+= 1"))

"""Offline checks for the Pi dependency graph in a published CycloneDX bundle."""

import base64
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PI = "@example/pi"
PI_PATH = "node_modules/" + PI


def integrity(payload):
    return "sha512-" + base64.b64encode(hashlib.sha512(payload).digest()).decode()


def module(version, **fields):
    return {"version": version, "integrity": integrity(version.encode()), **fields}


class GenerateSbomTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)
        self.compat = json.loads((ROOT / "app/src/main/assets/compatibility.json").read_text())
        self.manifest = {"name": PI, "version": "1.0.0", "dependencies": {"core": "1", "lib": "1"}}
        self.packages = {
            "": {"name": "ci", "version": "1", "dependencies": {PI: "1"}},
            "node_modules/core": module("1", dependencies={"lib": "2", "peer": "1"},
                                        optionalDependencies={"optional": "1"}),
            "node_modules/core/node_modules/lib": module("2"),
            "node_modules/lib": module("1"),
            "node_modules/peer": module("1", peerDependencies={"core": "1"}),
            "node_modules/unrelated": module("1"),
        }
        self.pack()

    def pack(self, legacy=False):
        members = {"package/package.json": self.manifest}
        if legacy:
            members["package/npm-shrinkwrap.json"] = {
                "packages": {**self.packages, "": self.manifest}
            }
        with tarfile.open(self.work / "pi.tgz", "w:gz") as archive:
            for path, value in members.items():
                raw = json.dumps(value).encode()
                info = tarfile.TarInfo(path)
                info.size = len(raw)
                archive.addfile(info, io.BytesIO(raw))
        raw = (self.work / "pi.tgz").read_bytes()
        self.compat["pi"] = {
            "package": PI, "version": "1.0.0", "npmIntegrity": integrity(raw),
            "npmShasum": hashlib.sha1(raw).hexdigest(), "gitHead": "a" * 40,
        }
        self.packages[PI_PATH] = {
            "version": "1.0.0", "integrity": integrity(raw),
            "dependencies": dict(self.manifest["dependencies"]),
        }

    def generate(self, external=True, error=None):
        (self.work / "compat.json").write_text(json.dumps(self.compat))
        lock = json.dumps({"lockfileVersion": 3, "packages": self.packages})
        (self.work / "package-lock.json").write_text(lock)
        command = [sys.executable, "-B", str(ROOT / "tools/generate_sbom.py"),
                   "--compatibility", "compat.json", "--pi-tarball", "pi.tgz",
                   "--output", "sbom.json"]
        if external:
            command.extend(["--package-lock", "package-lock.json"])
        result = subprocess.run(command, cwd=self.work, capture_output=True, text=True)
        if error:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(error, result.stderr)
            self.assertFalse((self.work / "sbom.json").exists())
            return
        self.assertEqual(result.returncode, 0, result.stderr)
        return (self.work / "sbom.json").read_bytes()

    def test_ci_lock_is_deterministic_scoped_and_resolves_nearest_dependencies(self):
        raw = self.generate()
        self.assertEqual(raw, self.generate())
        doc = json.loads(raw)
        items = {c["bom-ref"]: c for c in doc["components"]}
        self.assertEqual(len(items), len(doc["components"]))
        self.assertFalse({"ci", "unrelated"} & {c["name"] for c in items.values()})
        edges = {e["ref"]: e["dependsOn"] for e in doc["dependencies"]}
        pi = "pkg:npm/%40example/pi@1.0.0"
        self.assertEqual(edges[pi], ["pkg:npm/core@1", "pkg:npm/lib@1"])
        self.assertEqual(edges["pkg:npm/core@1"], ["pkg:npm/lib@2", "pkg:npm/peer@1"])
        self.assertEqual(edges["pkg:npm/peer@1"], ["pkg:npm/core@1"])
        props = {entry["name"]: entry["value"] for entry in items[pi]["properties"]}
        self.assertEqual(props["pideck:resolution"], "ci-package-lock")
        self.assertEqual(props["pideck:lockSha256"],
                         hashlib.sha256((self.work / "package-lock.json").read_bytes()).hexdigest())
        tarkh = next(c for c in items.values() if c["name"] == "tarkh")
        self.assertIn(tarkh["bom-ref"], edges[doc["metadata"]["component"]["bom-ref"]])
        self.assertEqual(tarkh["hashes"][0]["content"], self.compat["tarkh"]["sha256"])
        optimized = next(c for c in items.values() if c["name"] == "tarkh-i8mm")
        self.assertIn(optimized["bom-ref"], edges[doc["metadata"]["component"]["bom-ref"]])
        self.assertEqual(optimized["hashes"][0]["content"], self.compat["tarkh"]["optimizedSha256"])
        self.assertEqual(optimized["properties"][1]["value"], "lib/arm64-v8a/libquanta_core_i8mm.so")
        self.assertEqual(tarkh["externalReferences"][1]["hashes"][0]["content"],
                         self.compat["tarkh"]["apkSha256"])

    def test_previous_pi_can_use_its_own_shrinkwrap(self):
        del self.compat["tarkh"]
        del self.packages[PI_PATH]
        self.pack(legacy=True)
        raw = self.generate(external=False)
        self.assertIn(b"bundled-npm-shrinkwrap", raw)
        self.assertNotIn(b"ci-package-lock", raw)

    def test_requires_lock_when_pi_omits_shrinkwrap(self):
        self.generate(external=False, error="--package-lock")

    def test_mismatched_pi_or_dependencies_are_rejected(self):
        original = self.packages[PI_PATH]
        for changes, error in (
            ({"name": "other"}, "name or version mismatch"),
            ({"version": "1.0.1"}, "name or version mismatch"),
            ({"integrity": integrity(b"other")}, "integrity mismatch"),
            ({"dependencies": {}}, "differs from the pinned package"),
        ):
            with self.subTest(changes=changes):
                self.packages[PI_PATH] = {**original, **changes}
                self.generate(error=error)

    def test_missing_required_transitive_dependency_is_rejected(self):
        del self.packages["node_modules/peer"]
        self.generate(error="Missing dependency peer")

    def test_altered_tarball_is_rejected_even_with_a_valid_lock(self):
        with (self.work / "pi.tgz").open("ab") as stream:
            stream.write(b"changed")
        self.generate(error="tarball integrity mismatch")


if __name__ == "__main__":
    unittest.main()

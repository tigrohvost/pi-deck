"""Offline checks for Tarkh release integrity and Android packaging."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
ASSETS = ROOT / "app/src/main/assets"
VENDOR = ROOT / "tools/vendor_tarkh_android.sh"


class TarkhVendorTest(unittest.TestCase):
    def test_release_metadata_and_context_agree(self):
        native = json.loads((ASSETS / "native-runtime.json").read_text())
        compatibility = json.loads((ASSETS / "compatibility.json").read_text())
        release = native["tarkh"]
        self.assertEqual(release["build"], "tarkh-2.4.2")
        for name, value in release.items():
            self.assertEqual(compatibility["tarkh"][name], value)
        hashes = {entry["name"]: entry["sha256"] for entry in native["files"]}
        self.assertEqual(hashes[release["file"]], release["sha256"])
        self.assertEqual(hashes[release["optimizedFile"]], release["optimizedSha256"])
        self.assertNotEqual(release["file"], release["optimizedFile"])
        for sidecar in compatibility["llamaCpp"]["sidecars"]:
            if "file" in sidecar:
                self.assertEqual(hashes[sidecar["file"]], sidecar["sha256"])
            if "optimizedFile" in sidecar:
                self.assertEqual(hashes[sidecar["optimizedFile"]], sidecar["optimizedSha256"])

        notice = (ASSETS / "licenses/TARKH-NOTICE").read_text()
        script = VENDOR.read_text()
        self.assertIn(release["commit"], notice)
        for name in ("apkUrl", "apkSha256", "file", "sha256", "optimizedFile", "optimizedSha256"):
            self.assertIn(release[name], notice)
            self.assertIn(release[name], script)
        self.assertIn(VENDOR.name, (ROOT / "tools/vendor_llama_android.sh").read_text())

        catalog = json.loads((ASSETS / "models-v2.json").read_text())
        runtime = next(m["runtime"] for m in catalog["models"] if m["id"] == "qwen4-tarkh")
        schema = json.loads((ROOT / "schemas/models-v2.schema.json").read_text())
        constraint = schema["$defs"]["model"]["allOf"][0]["then"]["properties"]["runtime"]["properties"]
        self.assertEqual(runtime["minimumLlamaCppVersion"], release["build"])
        for name, size in (("recommendedContext", 16384), ("maximumTestedContext", 65536)):
            self.assertEqual(compatibility["tarkh"][name], size)
            self.assertEqual(runtime[name], size)
        for name in ("minimumLlamaCppVersion", "recommendedContext", "maximumTestedContext"):
            self.assertEqual(constraint[name]["const"], runtime[name])

    def test_vendor_rejects_changed_apk_before_replacing_server(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "server.so"
            baseline = Path(directory) / "libquanta_core.so"
            baseline.write_bytes(b"existing baseline")
            source = Path(directory) / "untrusted.apk"
            target.write_bytes(b"existing server")
            source.write_bytes(b"wrong release")
            result = subprocess.run(
                [str(VENDOR), str(target)],
                env={**os.environ, "PIDECK_TARKH_APK": str(source)},
                capture_output=True,
                timeout=10,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"source.apk", result.stdout)
            self.assertEqual(target.read_bytes(), b"existing server")
            self.assertEqual(baseline.read_bytes(), b"existing baseline")
            self.assertEqual(set(Path(directory).iterdir()), {target, baseline, source})

    @unittest.skipUnless(os.environ.get("PIDECK_TARKH_APK"), "no offline Tarkh APK supplied")
    def test_vendor_extracts_only_the_two_manifest_members(self):
        release = json.loads((ASSETS / "native-runtime.json").read_text())["tarkh"]
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / release["optimizedFile"]
            baseline = Path(directory) / release["file"]
            subprocess.run([str(VENDOR), str(target)], check=True, timeout=30)
            self.assertEqual(set(Path(directory).iterdir()), {target, baseline})
            self.assertEqual(hashlib.sha256(target.read_bytes()).hexdigest(), release["optimizedSha256"])
            self.assertEqual(hashlib.sha256(baseline.read_bytes()).hexdigest(), release["sha256"])

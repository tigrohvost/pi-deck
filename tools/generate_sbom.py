#!/usr/bin/env python3
"""Generate a deterministic CycloneDX SBOM from pinned Pi and its resolved npm dependencies."""

from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import io
import json
import re
import tarfile
import urllib.parse
import uuid
from pathlib import Path
from typing import Any


def npm_purl(name: str, version: str) -> str:
    if name.startswith("@") and "/" in name:
        namespace, package = name.split("/", 1)
        encoded_name = urllib.parse.quote(namespace, safe="") + "/" + urllib.parse.quote(
            package, safe=""
        )
    else:
        encoded_name = urllib.parse.quote(name, safe="")
    return "pkg:npm/" + encoded_name + "@" + version


def package_name(path: str, package: dict[str, Any]) -> str | None:
    declared = package.get("name")
    if isinstance(declared, str):
        return declared
    marker = "node_modules/"
    if marker not in path:
        return None
    return path.rsplit(marker, 1)[1]


def component(name: str, version: str, kind: str = "library") -> dict[str, Any]:
    return {
        "type": kind,
        "name": name,
        "version": version,
        "bom-ref": npm_purl(name, version),
        "purl": npm_purl(name, version),
    }


def integrity_hash(value: str) -> dict[str, str]:
    try:
        algorithm, encoded = value.split("-", 1)
        if algorithm != "sha512":
            raise ValueError("unsupported algorithm")
        raw = base64.b64decode(encoded, validate=True)
    except (ValueError, binascii.Error) as error:
        raise ValueError("Invalid npm SHA-512 integrity") from error
    if len(raw) != 64:
        raise ValueError("Invalid npm SHA-512 digest length")
    return {"alg": "SHA-512", "content": raw.hex()}


def verified_pi_hashes(raw_tarball: bytes, metadata: dict[str, Any]) -> list[dict[str, str]]:
    expected_sha512 = integrity_hash(metadata["npmIntegrity"])["content"]
    expected_sha1 = metadata["npmShasum"]
    actual_sha512 = hashlib.sha512(raw_tarball).hexdigest()
    actual_sha1 = hashlib.sha1(raw_tarball).hexdigest()
    if actual_sha512 != expected_sha512 or actual_sha1 != expected_sha1:
        raise ValueError("Pinned Pi tarball integrity mismatch")
    return [
        {"alg": "SHA-1", "content": actual_sha1},
        {"alg": "SHA-512", "content": actual_sha512},
    ]


def sidecar_component(metadata: dict[str, Any]) -> dict[str, Any]:
    try:
        flavor = metadata["flavor"]
        build = metadata["build"]
        repository = metadata["repository"]
        commit = metadata["commit"]
        sha256 = metadata["sha256"]
    except (KeyError, TypeError) as error:
        raise ValueError("Native sidecar metadata is incomplete") from error
    if (
        not isinstance(flavor, str)
        or re.fullmatch(r"[a-z0-9][a-z0-9._-]+", flavor) is None
        or not isinstance(build, str)
        or not build
        or not isinstance(repository, str)
        or not repository.startswith("https://github.com/")
        or not isinstance(commit, str)
        or re.fullmatch(r"[0-9a-f]{40}", commit) is None
        or not isinstance(sha256, str)
        or re.fullmatch(r"[0-9a-f]{64}", sha256) is None
    ):
        raise ValueError("Native sidecar metadata is unsafe")
    reference = (
        "pkg:generic/llama-cpp-"
        + urllib.parse.quote(flavor, safe="")
        + "@"
        + urllib.parse.quote(build, safe="")
    )
    return {
        "type": "library",
        "name": "llama-cpp-" + flavor,
        "version": build,
        "bom-ref": reference,
        "purl": reference,
        "hashes": [{"alg": "SHA-256", "content": sha256}],
        "externalReferences": [
            {"type": "vcs", "url": repository + "#" + commit}
        ],
        "properties": [
            {"name": "pideck:runtimeFlavor", "value": flavor},
            {"name": "pideck:sourceCommit", "value": commit},
            {"name": "pideck:resolution", "value": "pinned-source-build"},
        ],
    }


def tarkh_component(metadata: dict[str, Any], *, optimized: bool = False) -> dict[str, Any]:
    """Describe the upstream APK and the extracted ELF separately."""
    name = "tarkh-i8mm" if optimized else "tarkh"
    member = metadata["optimizedFile" if optimized else "file"]
    digest = metadata["optimizedSha256" if optimized else "sha256"]
    version = metadata["build"].removeprefix("tarkh-")
    if (not re.fullmatch(r"tarkh-[0-9]+(?:[.][0-9]+)+", metadata["build"])
            or not re.fullmatch(r"lib[A-Za-z0-9._-]+[.]so", member)
            or not re.fullmatch(r"[a-f0-9]{40}", metadata["commit"])
            or not re.fullmatch(r"[a-f0-9]{64}", digest)
            or not re.fullmatch(r"[a-f0-9]{64}", metadata["apkSha256"])
            or not metadata["repository"].startswith("https://github.com/")
            or not metadata["apkUrl"].startswith("https://github.com/")):
        raise ValueError("Invalid Tarkh provenance")
    ref = f"pkg:generic/{name}@{version}"
    return {
        "type": "library", "name": name, "version": version,
        "bom-ref": ref, "purl": ref,
        "hashes": [{"alg": "SHA-256", "content": digest}],
        "externalReferences": [
            {"type": "vcs", "url": metadata["repository"] + "#" + metadata["commit"]},
            {"type": "distribution", "url": metadata["apkUrl"],
             "hashes": [{"alg": "SHA-256", "content": metadata["apkSha256"]}]},
        ],
        "properties": [
            {"name": "pideck:resolution", "value": "pinned-upstream-apk"},
            {"name": "pideck:apkMember", "value": "lib/arm64-v8a/" + member},
        ],
    }


def pi_packages(raw: bytes, pi: dict[str, Any], package_lock: Path | None):
    """Use the verified bytes for both archive inspection and package identity."""
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz") as archive:
        if package_lock is None:
            if "package/npm-shrinkwrap.json" not in archive.getnames():
                raise ValueError("Pi has no bundled shrinkwrap. Supply --package-lock from the CI install.")
            with archive.extractfile("package/npm-shrinkwrap.json") as stream:
                lock = stream.read()
            origin, root = "bundled-npm-shrinkwrap", ""
        else:
            with archive.extractfile("package/package.json") as stream:
                manifest = json.load(stream)
            if (manifest.get("name"), manifest.get("version")) != (pi["package"], pi["version"]):
                raise ValueError("Pi tarball package name or version mismatch")
            lock = package_lock.read_bytes()
            origin, root = "ci-package-lock", "node_modules/" + pi["package"]

    packages = json.loads(lock)["packages"]
    if not isinstance(packages, dict) or not isinstance(packages.get(root), dict):
        raise ValueError("Missing Pi root in npm lock")
    entry = packages[root]
    if package_name(root, entry) != pi["package"] or entry.get("version") != pi["version"]:
        raise ValueError("Pi lock package name or version mismatch")
    if package_lock is not None:
        if entry.get("integrity") != pi["npmIntegrity"] or entry.get("link"):
            raise ValueError("Pi lock integrity mismatch")
        for field in ("dependencies", "optionalDependencies", "peerDependencies"):
            if entry.get(field, {}) != manifest.get(field, {}):
                raise ValueError("Pi lock differs from the pinned package: " + field)
    return packages, root, origin, hashlib.sha256(lock).hexdigest()


def resolve_dependency(packages: dict, path: str, name: str) -> str | None:
    # A scoped package still occupies one node_modules level.
    while True:
        candidate = (path + "/" if path else "") + "node_modules/" + name
        if candidate in packages:
            return candidate
        if not path:
            return None
        path = path.rpartition("/node_modules/")[0]


def npm_graph(packages: dict, root: str):
    """Walk only Pi's dependency tree. Ignore unrelated packages in the CI prefix."""
    components, edges, seen = {}, {}, set()
    pending = [root]
    while pending:
        path = pending.pop()
        if path in seen:
            continue
        seen.add(path)
        package = packages[path]
        name, version = package_name(path, package), package.get("version")
        if not name or not isinstance(version, str) or not version:
            raise ValueError("Incomplete npm lock entry: " + path)
        item = component(name, version, "application" if path == root else "library")
        item["hashes"] = [integrity_hash(package["integrity"])] if "integrity" in package else []
        if root and not item["hashes"]:
            raise ValueError("Missing npm integrity for " + path)
        ref = item["bom-ref"]
        if ref in components and components[ref] != item:
            raise ValueError("Conflicting npm lock entries for " + ref)
        components[ref] = item
        targets = edges.setdefault(ref, set())
        required = set(package.get("dependencies", {}))
        optional = set(package.get("optionalDependencies", {}))
        peers = set(package.get("peerDependencies", {}))
        for dep in sorted(required | optional | peers):
            target = resolve_dependency(packages, path, dep)
            if target is None:
                optional_peer = package.get("peerDependenciesMeta", {}).get(dep, {}).get("optional")
                if dep not in optional and (dep in required or not optional_peer):
                    raise ValueError(f"Missing dependency {dep} for {name}")
                continue
            child = packages[target]
            targets.add(npm_purl(package_name(target, child), child["version"]))
            pending.append(target)
    return components, edges


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--pi-tarball", type=Path, required=True)
    parser.add_argument(
        "--package-lock", type=Path, help="CI package-lock.json for Pi without a bundled shrinkwrap"
    )
    parser.add_argument(
        "--compatibility",
        type=Path,
        default=Path("app/src/main/assets/compatibility.json"),
    )
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    compatibility = json.loads(args.compatibility.read_text(encoding="utf-8"))
    pi = compatibility["pi"]
    try:
        raw_tarball = args.pi_tarball.read_bytes()
        pi_hashes = verified_pi_hashes(raw_tarball, pi)
        packages, root, origin, lock_hash = pi_packages(raw_tarball, pi, args.package_lock)
        components_by_ref, dependencies = npm_graph(packages, root)
        tarkh_components = []
        if "tarkh" in compatibility:
            release = compatibility["tarkh"]
            tarkh_components.append(tarkh_component(release))
            if "optimizedFile" in release or "optimizedSha256" in release:
                tarkh_components.append(tarkh_component(release, optimized=True))
    except (KeyError, TypeError, ValueError, AttributeError, OSError, tarfile.TarError) as error:
        raise SystemExit(f"Cannot generate SBOM: {error}") from error

    pi_ref = npm_purl(pi["package"], pi["version"])
    components_by_ref[pi_ref]["hashes"] = pi_hashes
    components_by_ref[pi_ref]["properties"] = [
        {"name": "pideck:npmGitHead", "value": pi["gitHead"]},
        {"name": "pideck:resolution", "value": origin},
        {"name": "pideck:lockSha256", "value": lock_hash},
    ]

    app_version = compatibility["appVersion"]
    app_ref = f"pkg:apk/dev.pideck.app@{app_version}"
    app = {
        "type": "application",
        "name": "PI//DECK Android",
        "version": app_version,
        "bom-ref": app_ref,
        "purl": app_ref,
        "properties": [
            {"name": "pideck:baselineCommit", "value": compatibility["baselineCommit"]},
            {
                "name": "pideck:modelManifestSchema",
                "value": str(compatibility["modelManifestSchema"]),
            },
            {
                "name": "pideck:nodeMinimum",
                "value": compatibility["node"]["minimumVersion"],
            },
            {
                "name": "pideck:llamaCppRange",
                "value": (
                    compatibility["llamaCpp"]["minimumVersion"]
                    + ".."
                    + compatibility["llamaCpp"]["maximumTestedVersion"]
                ),
            },
        ],
    }
    native_components = []
    for name, version in (
        ("termux", compatibility["termux"]["minimumVersion"]),
        ("nodejs", ">=" + compatibility["node"]["minimumVersion"]),
        ("python", "termux-repository-resolved"),
        ("llama-cpp", compatibility["llamaCpp"]["maximumTestedVersion"]),
        ("curl", "termux-repository-resolved"),
        ("git", "termux-repository-resolved"),
        ("ripgrep", "termux-repository-resolved"),
        ("jq", "termux-repository-resolved"),
        ("procps", "termux-repository-resolved"),
        ("termux-exec", "termux-repository-resolved"),
        ("termux-api", compatibility["termuxApi"]["minimumVersion"]),
    ):
        reference = f"pkg:generic/termux-{name}@{urllib.parse.quote(version, safe='')}"
        native_components.append(
            {
                "type": "framework" if name == "termux" else "library",
                "name": name,
                "version": version,
                "bom-ref": reference,
                "purl": reference,
                "properties": [
                    {
                        "name": "pideck:resolution",
                        "value": (
                            "exact-compatible-build"
                            if name == "llama-cpp"
                            else "resolved-on-device-by-termux-pkg"
                        ),
                    }
                ],
            }
        )
    native_components.extend(
        sidecar_component(value)
        for value in compatibility["llamaCpp"].get("sidecars", [])
    )
    native_components.extend(tarkh_components)
    ordered_components = [app] + sorted(
        [*components_by_ref.values(), *native_components],
        key=lambda item: item["bom-ref"],
    )
    fingerprint = hashlib.sha256(
        "\n".join(item["bom-ref"] for item in ordered_components).encode("utf-8")
    ).hexdigest()
    document = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "serialNumber": f"urn:uuid:{uuid.uuid5(uuid.NAMESPACE_URL, fingerprint)}",
        "version": 1,
        "metadata": {"component": app},
        "components": ordered_components[1:],
        "dependencies": [
            {
                "ref": app_ref,
                "dependsOn": sorted(
                    [
                        pi_ref,
                        *(item["bom-ref"] for item in native_components),
                    ]
                ),
            },
            *[
                {"ref": reference, "dependsOn": sorted(targets)}
                for reference, targets in sorted(dependencies.items())
            ],
        ],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps(document, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

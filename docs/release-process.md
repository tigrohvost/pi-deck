# Release process

## Local verification

Start from a clean checkout on Linux x86-64 with JDK 21, Android SDK command-line tools,
Python 3.11 or later, Node.js 22.19 or later and npm. Set `ANDROID_HOME` to the SDK directory.
The vendor script builds the pinned llama.cpp libraries and extracts Tarkh from an upstream
APK after verifying the APK and library checksums. Gradle checks the entire native set.

```sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  "platforms;android-35" "build-tools;35.0.0" "cmake;3.22.1" \
  "ndk;27.1.12297006" "ndk;28.2.13676358"
export ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/27.1.12297006"
export PIDECK_NANBEIGE_NDK_ROOT="$ANDROID_HOME/ndk/28.2.13676358"
export PIDECK_K2_NDK_ROOT="$PIDECK_NANBEIGE_NDK_ROOT"
export PIDECK_PRISM_NDK_ROOT="$PIDECK_NANBEIGE_NDK_ROOT"
./tools/vendor_llama_android.sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest assembleRelease
python3 -B -m unittest discover -s tests/runtime -v
python3 -B -m unittest discover -s tests/tools -v
python3 tools/validate_benchmark.py
node --test tests/extensions/*.test.mjs
```

Without injected production signing credentials, `assembleRelease` produces an unsigned APK.

## Pi protocol and dependency inventory

Use an empty `build/pi-protocol` directory. The protocol checks require ripgrep and pytest.
Keep the same lock file for the tests and the CycloneDX software bill of materials (SBOM).

```sh
mkdir -p build/pi-protocol
npm install --prefix build/pi-protocol --ignore-scripts --no-audit --no-fund \
  @earendil-works/pi-coding-agent@1.12.0
modules="$PWD/build/pi-protocol/node_modules"
PIDECK_PI_BIN="$modules/.bin/pi" python3 -B -m unittest discover -s tests/protocol -v
node tests/extensions/run_extension_checks.mjs "$modules"
node tests/extensions/run_audit_checks.mjs "$modules"
node tests/extensions/run_navigation_checks.mjs "$modules"
npm pack @earendil-works/pi-coding-agent@1.12.0 --ignore-scripts \
  --pack-destination build/pi-protocol
python3 tools/generate_sbom.py \
  --pi-tarball build/pi-protocol/earendil-works-pi-coding-agent-1.12.0.tgz \
  --package-lock build/pi-protocol/package-lock.json \
  --output build/supply-chain/pi-deck.cdx.json
```

The generator verifies the tarball against `compatibility.json` and checks the Pi entry
in the lock against the pinned package. The graph starts at Pi and follows installed
dependencies through their nearest `node_modules` directory. For older Pi releases with
a bundled `npm-shrinkwrap.json`, omit `--package-lock` and supply the matching compatibility
file with `--compatibility`.

## Device acceptance

Run the exact sideload candidate through the release-visible device path. The
default `install -r` preserves app data. Use `--skip-install` only for a matching APK
already installed on the device. The runner verifies its hash.

```sh
python3 tools/adb_release_acceptance.py \
  --serial DEVICE_SERIAL \
  --apk build/release/pi-deck.apk \
  --report build/release/device-acceptance.json \
  --screen-cycle
```

The runner fails closed unless the installed APK hash equals the input, linked
boot never flashes a repair card, READY returns, an exact answer and a real
approved `pideck_bash` read of `/proc/sys/kernel/random/uuid` complete with a
UUID-shaped result, release-visible diagnostics show both terminal records,
lifecycle survives, and no app crash/LMK is observed. It bounds diagnostics by
a device timestamp and never clears the shared logcat buffer. A full secure
reboot still needs the owner to unlock Android once. A run with a debug key checks sideload readiness only.

## Production signing

Keep the long-lived release key outside the repository. Configure the following CI secrets.

```text
PIDECK_RELEASE_KEYSTORE_B64
PIDECK_RELEASE_STORE_PASSWORD
PIDECK_RELEASE_KEY_ALIAS
PIDECK_RELEASE_KEY_PASSWORD
```

Every push to `main` (and a manual run on `main`) signs the exact unsigned
release APK that passed the build, unit tests, lint and runtime checks. Download
`pi-deck-signed-release` from the successful Actions run. Pull requests receive
debug and unsigned artifacts without access to signing secrets.

The repository variable `PIDECK_RELEASE_CERT_SHA256` pins the expected APK
certificate. CI checks it with `apksigner`, rejects Android Debug certificates
and debuggable APKs, and checks 16 KiB ZIP alignment. The signing key is
long-lived and must be retained for future in-place upgrades.

For a public GitHub Release, create an annotated OpenPGP-signed `v*` tag whose
version matches `versionName` in `app/build.gradle.kts`. CI verifies the tag
against `.github/release-signing.asc` read from `origin/main`, and checks that
the release commit belongs to `main`. The repository pins the verification key
independently of the GitHub Verified badge. Keep the private tag key outside Git
and CI. Use the dedicated signing key for the release tag.

```sh
GNUPGHOME="${XDG_DATA_HOME:-$HOME/.local/share}/pi-deck/release-tag-gnupg" \
  git -c gpg.format=openpgp \
  -c user.signingkey=15D57AAB416AC7C871D3EFAA1D9744520A6282C5 \
  tag -s v0.3.0-alpha33 -m 'PI//DECK 0.3.0-alpha33'
git push origin v0.3.0-alpha33
```

The active tag key is `15D57AAB416AC7C871D3EFAA1D9744520A6282C5`.
Keep the keyring and its revocation certificate backed up in owner-controlled storage.
The previous public key `E683F63AE7A8345F7B39EF9112A3798831C3741F` remains in
the verification bundle so historical tags can still be verified. The APK signing
certificate in GitHub Actions is independent of this tag key rotation.
Production-signed APK upgrades retain signature compatibility.

The tag workflow publishes the following assets.

- Production-signed `pi-deck.apk`, checksums and source commit
- APK version, ABI and signing-certificate reports
- Model, compatibility and native-runtime manifests
- CycloneDX SBOM covering the CI Pi dependency graph, native components and Termux requirements
- Build instructions, implementation baseline and release manifest

Versions containing a hyphen (such as `alpha14`) are published as prereleases.
Private keystores and passwords must never be committed. Missing signing
inputs, a wrong tag/version/certificate, or a failed validation blocks release.

Earlier test APKs used the Android Debug certificate. The production key is
different, so Android cannot install a production APK over a debug-signed app
with the same package name. Preserve/export existing data before any manual
migration. The release workflow leaves installed apps untouched.
Automated host checks do not replace acceptance of the exact APK on a handset.

## Reproducibility limits

Pi 1.12.0 ships without a bundled npm lock. The installer checks the pinned Pi
archive and resolves transitive dependencies on the device. The SBOM describes
the CI installation. Its Pi component records `pideck:resolution` and
`pideck:lockSha256`. Preserve that exact `package-lock.json` alongside the Pi tarball
and compatibility file to regenerate the same SBOM. Fresh npm resolutions can differ.

Termux `pkg` resolves native packages from the configured repository. The runtime
reports installed versions in the diagnostic manifest. The release process does
not guarantee reproducible Termux snapshots or byte-for-byte identical APK builds.

Runtime updates stage and smoke-test the exact Pi version, then atomically
switch the active symlink. A failed reinstall restores the previous target.
User `AGENTS.md`, models and sessions are outside the replaced runtime tree.

## Verified publication and retry (alpha17+)

The signing job creates `release-manifest.json` with all eleven original asset
names, exact sizes, SHA-256 hashes, source commit, version tag and certificate
pin. Publication runs in a separate job that downloads the immutable
`pi-deck-signed-release` artifact. It creates a draft, retries interrupted
uploads at most three times, downloads every file, verifies the complete
manifest and APK signature/ZIP alignment/version/native contents, then publishes.
A failed upload leaves the draft unpublished. Existing matching files are
reused. A starter or corrupt metadata asset can be replaced only after checking
its membership in the exact release and rechecking the tag's commit.

If publication fails, rerun **failed jobs**, preserving the successful signing
job's artifact. Do not rebuild or re-sign that version. The publisher refuses
to replace a different already-uploaded APK. It never creates or moves tags.
For a deliberate repair, download the original signed artifact and use the publisher directly.

```sh
python3 tools/publish_release.py --repository tigrohvost/pi-deck \
  --bundle build/release --commit "$SOURCE_COMMIT" --tag "$RELEASE_TAG" \
  --certificate "$PIDECK_RELEASE_CERT_SHA256" \
  --build-tools "$ANDROID_HOME/build-tools/35.0.0" --repair-published
```

This uses `gh` authentication (`GH_TOKEN` in Actions) and writes a non-secret
JSON action journal. A local-only verification uses the same arguments with
`tools/verify_release_bundle.py`, omitting repository/repair options. The
manifest lists `SHA256SUMS`, which covers the other ten original assets.
The manifest itself has no self-reference.

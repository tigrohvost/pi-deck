# Implementation baseline

## Release inputs

For the exact revision, use the `SOURCE_COMMIT` file and the signed APK in the same release bundle.
The source repository is [tigrohvost/pi-deck](https://github.com/tigrohvost/pi-deck).
The Android app uses Java 17, Android Views and API 26 or later on arm64.
Termux hosts the Pi command-line agent and Python bridge.

- `compatibility.json` pins `@earendil-works/pi-coding-agent@1.12.0` by npm SHA-512 and SHA-1. Pi requires Node.js 22.19.0 or later. The protocol tests run against that Pi version.
- Pi 1.12.0 ships without `npm-shrinkwrap.json`. The CycloneDX file `pi-deck.cdx.json` describes the dependencies resolved for CI protocol tests. Termux resolves transitive packages at installation time. The Pi component identifies the source of the graph and the SHA-256 of the lock file.
- `native-runtime.json` records llama.cpp `b13159`, its patches, the additional engines and the size and hash of each arm64 library. The Tarkh 2.4.2 i8mm binary comes from the upstream APK. Its APK and ELF hashes are checked separately. See `app/src/main/assets/licenses/TARKH-NOTICE` in the source tree.
- `models-v2.json` records model profiles and download metadata. The user downloads or imports the weights separately.
- `compatibility.json` also specifies the accepted Termux package version and signing certificate for `RUN_COMMAND`.

Use `BUILD-INSTRUCTIONS.md` in the release bundle or `docs/release-process.md` in a checkout for build and verification commands.

## Historical baseline

The original hardening work started from `main` at `40e477af89781bcd2dd2573cf985238041292658`
with `pi-deck_codex_spec_ru.md` 1.0 dated 2026-07-26. Its initial release was `0.3.0-alpha1`.
`IMPLEMENTATION_REPORT.md` records the original validation and environment-specific exceptions.

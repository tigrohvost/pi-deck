#!/usr/bin/env bash
# Extract only the pinned i8mm server, without installing or executing the vendor APK.
set -euo pipefail

apk_url='https://github.com/RubenTorney/tarkh/releases/download/v2.4.2/Tarkh-v2.4.2-arm64.apk'
apk_sha256='e1ad5fa808a5eaa1f6c081f6b254967661ed37c497822e5012945fccae22482e'
elf_sha256='2e680f9e8249a7afa6f0d476a667e43cf5c5b90430ea168fc1a072b09af9b376'
member='lib/arm64-v8a/libquanta_core_i8mm.so'
repo_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
destination="${1:-${repo_dir}/app/src/main/jniLibs/arm64-v8a/libquanta_core_i8mm.so}"

mkdir -p -- "$(dirname -- "${destination}")"
stage="$(mktemp -d "$(dirname -- "${destination}")/.tarkh.XXXXXXXX")"
trap 'rm -rf -- "${stage}"' EXIT
if [[ -n "${PIDECK_TARKH_APK:-}" ]]; then
    cp -- "${PIDECK_TARKH_APK}" "${stage}/source.apk"
else
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --retry 3 --connect-timeout 20 --max-time 300 --output "${stage}/source.apk" "${apk_url}"
fi

(
    cd "${stage}"
    printf '%s  source.apk\n' "${apk_sha256}" | sha256sum --check -
    unzip -p source.apk "${member}" > server.so
    printf '%s  server.so\n' "${elf_sha256}" | sha256sum --check -
)
mv -f -- "${stage}/server.so" "${destination}"

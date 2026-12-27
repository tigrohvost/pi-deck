# Install and verify the versioned CLI before replacing any live runtime files.
printf '[03/06] installing pinned Pi package\n'

node -e '
  const actual = process.versions.node.split(".").map(Number);
  const minimum = process.argv[1].split(".").map(Number);
  for (let i = 0; i < 3; i++) {
    if ((actual[i] || 0) > (minimum[i] || 0)) process.exit(0);
    if ((actual[i] || 0) < (minimum[i] || 0)) process.exit(33);
  }
' "$NODE_MINIMUM" || {
  printf 'Node.js %s or newer is required by Pi %s\n'     "$NODE_MINIMUM" "$PI_VERSION" >&2
  exit 33
}
PI_TARGET="$RUNTIME/pi/$PI_VERSION"
PI_BINARY="$PI_TARGET/node_modules/.bin/pi"
if [ ! -x "$PI_BINARY" ] ||    [ "$(LD_PRELOAD="$PREFIX/lib/libtermux-exec.so"      "$PI_BINARY" --version 2>/dev/null || true)" != "$PI_VERSION" ]; then
  PREVIOUS_TARGET=
  if [ -e "$PI_TARGET" ]; then
    QUARANTINE="$RUNTIME/pi/quarantine-$PI_VERSION-$(date +%s)-$$"
    mv "$PI_TARGET" "$QUARANTINE"
    PREVIOUS_TARGET="$QUARANTINE"
    printf 'Previous incomplete Pi install moved to %s\n' "$QUARANTINE"
  fi
  STAGE="$(mktemp -d "$RUNTIME/.pi-install.XXXXXX")"
  cleanup_stage() {
    case "$STAGE" in "$RUNTIME"/.pi-install.*) rm -rf -- "$STAGE" ;; esac
  }
  rollback_pi() {
    status=$?
    trap - EXIT HUP INT TERM
    cleanup_stage
    if [ "$status" -ne 0 ] && [ -n "$PREVIOUS_TARGET" ]        && [ -e "$PREVIOUS_TARGET" ] && [ ! -e "$PI_TARGET" ]; then
      mv "$PREVIOUS_TARGET" "$PI_TARGET"
      printf 'Restored previous Pi installation after failed update\n' >&2
    fi
    exit "$status"
  }
  trap rollback_pi EXIT HUP INT TERM
  PACK_JSON="$(cd "$STAGE" && npm pack "$PI_PACKAGE@$PI_VERSION" --ignore-scripts --json)"
  ACTUAL_INTEGRITY="$(printf '%s' "$PACK_JSON" | jq -r '.[0].integrity')"
  PACKAGE_FILE="$(printf '%s' "$PACK_JSON" | jq -r '.[0].filename')"
  [ "$ACTUAL_INTEGRITY" = "$PI_INTEGRITY" ] || {
    printf 'Pi npm integrity mismatch\n' >&2
    exit 32
  }
  npm install --prefix "$STAGE/install" --ignore-scripts --no-audit --no-fund     "$STAGE/$PACKAGE_FILE"
  STAGED_PI="$STAGE/install/node_modules/.bin/pi"
  test -x "$STAGED_PI"
  [ "$(LD_PRELOAD="$PREFIX/lib/libtermux-exec.so"     "$STAGED_PI" --version)" = "$PI_VERSION" ]
  mv "$STAGE/install" "$PI_TARGET"
  trap - EXIT HUP INT TERM
  cleanup_stage
fi

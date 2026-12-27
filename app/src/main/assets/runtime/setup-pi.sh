# Sourced after the versioned files have been unpacked. Runs under set -eu and umask 077.
printf '[05/06] preserving workspace instructions\n'
cp "$RUNTIME/AGENTS.default.md" "$BASE/workspace/AGENTS.default.md.tmp"
chmod 600 "$BASE/workspace/AGENTS.default.md.tmp"
mv -f "$BASE/workspace/AGENTS.default.md.tmp" "$BASE/workspace/AGENTS.default.md"
if [ ! -e "$BASE/workspace/AGENTS.md" ]; then
  cp "$BASE/workspace/AGENTS.default.md" "$BASE/workspace/AGENTS.md"
  chmod 600 "$BASE/workspace/AGENTS.md"
  printf 'PIDECK_AGENTS_CREATED\n'
elif [ "$(sha256sum "$BASE/workspace/AGENTS.md" | cut -d ' ' -f 1)" = "f9f87851d06a895ea681c947bf647f3bf9315d564c0528822f7b37b90a6639c8" ]; then
  # Byte-identical to a template this APK shipped earlier: the user never
  # edited it, so it follows the current template instead of going stale.
  cp "$BASE/workspace/AGENTS.default.md" "$BASE/workspace/AGENTS.md.tmp"
  chmod 600 "$BASE/workspace/AGENTS.md.tmp"
  mv -f "$BASE/workspace/AGENTS.md.tmp" "$BASE/workspace/AGENTS.md"
  printf 'PIDECK_AGENTS_UPGRADED\n'
else
  printf 'PIDECK_AGENTS_PRESERVED\n'
  if ! cmp -s "$BASE/workspace/AGENTS.md" "$BASE/workspace/AGENTS.default.md"; then
    printf 'PIDECK_AGENTS_TEMPLATE_AVAILABLE: diff -u AGENTS.md AGENTS.default.md\n'
  fi
fi
PI_BINARY="$RUNTIME/pi/$PI_VERSION/node_modules/.bin/pi"
ln -sfn "$PI_BINARY" "$RUNTIME/bin/pi.new"
mv -f "$RUNTIME/bin/pi.new" "$RUNTIME/bin/pi"
chmod 700 "$RUNTIME/bin"
printf '[06/06] runtime self-check\n'
export PATH="$RUNTIME/bin:$PATH"
export PYTHONPATH="$RUNTIME"
export PI_CODING_AGENT_DIR="$BASE/pi"
export PI_CODING_AGENT_SESSION_DIR="$BASE/sessions"
export LD_PRELOAD="$PREFIX/lib/libtermux-exec.so"
python -m pideck_runtime.launcher bridge-stop
printf 'PI_VERSION='
pi --version
python -m pideck_runtime.launcher probe
printf 'PIDECK_CORE_READY\n'

package dev.pideck.app.core;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import java.io.DataOutputStream;
import java.util.zip.Deflater;

/** Installs the exact assets shipped in the APK into app-private Termux storage. */
public final class RuntimeAssetBundle {
    private static final int MAX_ASSET_BYTES = 2 * 1024 * 1024;
    // Intent extras are marshalled as UTF-16 on some Android builds. Keep ample headroom below
    // their approximately 512 KiB Binder transaction ceiling instead of failing asynchronously
    // after the UI has already entered its busy state.
    static final int MAX_INSTALL_SCRIPT_BYTES = 200 * 1024;
    private static final String PI_PACKAGE = "@earendil-works/pi-coding-agent";
    private static final String PI_VERSION = "1.12.0";
    private static final String PI_INTEGRITY =
            "sha512-DI7YaoRnLoudJD1Foj+eN1aqTuXowMkM8Biix+IAstlSNPOMSdcESqQO8/YGLenf/JZOBzt5Cgc4FZs+ZANtXQ==";
    private static final String NODE_MINIMUM = "22.19.0";
    // Keep related sources in the same DEFLATE window, especially models-v2 and model_store.
    // The installer size test covers both the shared dictionary and the transport overhead.
    private static final String[] ASSETS = {
            "compatibility.json",
            "models-v2.json",
            "runtime/pideck_runtime/model_store.py",
            "runtime/pideck-benchmark-fixture-v2.json",
            "runtime/prepare-pi.sh",
            "runtime/setup-pi.sh",
            "runtime/pideck-adaptive-thinking.ts",
            "runtime/pideck-local-cache.ts",
            "runtime/pideck-system-prompt.ts",
            "runtime/pideck-context-guard.ts",
            "runtime/AGENTS.default.md",
            "runtime/pideck-agent-base-prompt.md",
            "runtime/pideck-syntax-check.ts",
            "runtime/pideck-hashline-edit.ts",
            "runtime/pideck-run-tests.ts",
            "runtime/pideck-prefill.ts",
            "runtime/pideck-permission-gate.ts",
            "runtime/pideck-code-nav.ts",
            "runtime/pideck-web-tools.ts",
            "runtime/pideck-tool-router.ts",
            "runtime/pideck-plan-ledger.ts",
            "runtime/pideck_runtime/bridge.py",
            "runtime/pideck_runtime/server_supervisor.py",
            "runtime/pideck_runtime/common.py",
            "runtime/pideck_runtime/launcher.py",
            "runtime/pideck_runtime/__init__.py",
            "runtime/pideck-test-runner.py"
    };

    private RuntimeAssetBundle() {
    }

    /** The exact asset paths the installer copies onto the phone. */
    public static java.util.List<String> installedAssets() {
        return java.util.List.of(ASSETS);
    }

    public static String installCore(Context context) {
        return build(context, true);
    }

    public static String updateRuntime(Context context) {
        return build(context, false);
    }

    static String buildFromContents(Map<String, byte[]> contents, boolean installPackages) {
        StringBuilder script = new StringBuilder();
        script.append("""
                set -eu
                umask 077
                BASE="$HOME/.pideck"
                RUNTIME="$BASE/runtime"
                for dir in . runtime runtime/pideck_runtime runtime/bin runtime/pi workspace sessions session-archive models processes server bridge logs pi tool-results; do
                  mkdir -p "$BASE/$dir"
                  chmod 700 "$BASE/$dir"
                done
                """);
        if (installPackages) {
            script.append("""
                    export DEBIAN_FRONTEND=noninteractive
                    printf '[01/06] synchronizing Termux packages\\n'
                    UPDATE_LOG="$RUNTIME/pkg-update.log"
                    PACKAGE_SOURCE=configured
                    if pkg update -y >"$UPDATE_LOG" 2>&1; then
                      cat "$UPDATE_LOG"
                    else
                      update_status=$?
                      cat "$UPDATE_LOG" >&2
                      if ! grep -Eq \
                        'File has unexpected size|Hash Sum mismatch|Mirror sync in progress' \
                        "$UPDATE_LOG"; then
                        exit "$update_status"
                      fi
                      printf '%s\\n' \
                        'Configured Termux mirror is inconsistent; using the signed official repository.' \
                        >&2
                      OFFICIAL_SOURCE="$RUNTIME/termux-main-official.list"
                      OFFICIAL_SOURCE_PARTS="$RUNTIME/apt-sourceparts-empty"
                      mkdir -p "$OFFICIAL_SOURCE_PARTS"
                      chmod 700 "$OFFICIAL_SOURCE_PARTS"
                      printf '%s\\n' \
                        'deb https://packages.termux.dev/apt/termux-main stable main' \
                        >"$OFFICIAL_SOURCE.tmp"
                      chmod 600 "$OFFICIAL_SOURCE.tmp"
                      mv -f "$OFFICIAL_SOURCE.tmp" "$OFFICIAL_SOURCE"
                      official_termux_apt() {
                        apt-get \
                          -o "Dir::Etc::sourcelist=$OFFICIAL_SOURCE" \
                          -o "Dir::Etc::sourceparts=$OFFICIAL_SOURCE_PARTS" \
                          -o "APT::Get::List-Cleanup=0" \
                          -o "Acquire::Retries=2" \
                          "$@"
                      }
                      official_termux_apt update
                      PACKAGE_SOURCE=official
                    fi
                    rm -f "$UPDATE_LOG"
                    printf '[02/06] installing Termux agent runtime\\n'
                    # Node's ICU dependency is unversioned in Termux. Keep its ABI in sync
                    # and update libxml2 when it already links to the previous ICU.
                    XML_PACKAGE=
                    if dpkg-query -W libxml2 >/dev/null 2>&1; then XML_PACKAGE=libxml2; fi
                    if [ "$PACKAGE_SOURCE" = official ]; then
                      official_termux_apt install -y \
                        -o Dpkg::Options::=--force-confold \
                        nodejs npm libicu $XML_PACKAGE python curl git ripgrep jq procps termux-exec termux-api
                    else
                      pkg install -y -o Dpkg::Options::=--force-confold \
                        nodejs npm libicu $XML_PACKAGE python curl git ripgrep jq procps termux-exec termux-api
                    fi
                    """);
        } else {
            script.append("""
                    printf '[01/06] keeping native packages unchanged\\n'
                    for executable in node npm python jq; do
                      command -v "$executable" >/dev/null 2>&1 || {
                        printf 'Missing runtime executable: %s\\n' "$executable" >&2
                        exit 31
                      }
                    done
                    """);
        }
        script.append("export RUNTIME PI_PACKAGE=").append(shellQuote(PI_PACKAGE)).append('\n')
                .append("export PI_VERSION=").append(shellQuote(PI_VERSION)).append('\n')
                .append("export PI_INTEGRITY=").append(shellQuote(PI_INTEGRITY)).append('\n')
                .append("export NODE_MINIMUM=").append(shellQuote(NODE_MINIMUM)).append('\n');
        // A shared compression dictionary plus RFC 1924 Base85 keeps the install script well
        // below Binder's ceiling (~25% overhead vs ~33% for Base64). The heredoc delimiter uses
        // '.' which is outside the RFC 1924 alphabet so payload lines can never collide with it.
        // Length-prefixed bytes preserve every shipped asset exactly (no text transcoding).
        String encoded = encodeBase85(gzipAssets(packAssets(contents)));
        script.append("python -c ").append(shellQuote("""
                import base64,gzip,os,pathlib,re,struct,subprocess,sys
                raw=gzip.decompress(base64.b85decode(b''.join(sys.stdin.buffer.read().split())))
                count,raw=raw[0],raw[1:]
                substitutions=[]
                for _ in range(count):
                    size=raw[1]
                    substitutions.append((raw[:1],raw[2:2+size]))
                    raw=raw[2+size:]
                for marker,text in reversed(substitutions):
                    raw=raw.replace(marker,text)
                raw=re.sub(rb'\\xff(.)',lambda m:bytes([m[1][0]|128]),raw,flags=re.S)
                root=pathlib.Path(sys.argv[1]).resolve()
                offset=0
                assets=[]
                while offset<len(raw):
                    name_size,size=struct.unpack_from('>II',raw,offset)
                    offset+=8
                    if name_size>1024 or size>2*1024*1024 or offset+name_size+size>len(raw):
                        raise ValueError('Invalid runtime asset envelope')
                    name=raw[offset:offset+name_size].decode('utf-8')
                    offset+=name_size
                    target=root/name
                    if not target.resolve().is_relative_to(root) or target.is_symlink():
                        raise ValueError('Unsafe runtime asset path')
                    assets.append((target,raw[offset:offset+size]))
                    offset+=size
                if not assets or len(assets)>128 or len({str(p) for p,_ in assets})!=len(assets):
                    raise ValueError('Invalid runtime asset set')
                if '--prepare-pi' in sys.argv[2:]:
                    # Leave the previous runtime and symlink intact if npm or verification fails.
                    prepare=dict(assets)[root/'prepare-pi.sh']
                    status=subprocess.run(['bash','-eu','-c',prepare],stdin=subprocess.DEVNULL).returncode
                    if status:sys.exit(status)
                    print('[04/06] installing versioned runtime assets',flush=True)
                for target,data in assets:
                    temporary=target.with_name(target.name+'.tmp')
                    fd=os.open(temporary,os.O_WRONLY|os.O_CREAT|os.O_TRUNC|os.O_NOFOLLOW,0o600)
                    with os.fdopen(fd,'wb') as stream:
                        stream.write(data)
                        stream.flush()
                        os.fsync(stream.fileno())
                    os.chmod(temporary,0o600)
                    os.replace(temporary,target)
                """)).append(" \"$RUNTIME\" --prepare-pi <<'PIDECK_ASSETS.EOF'\n");
        for (int offset = 0; offset < encoded.length(); offset += 4096) {
            script.append(encoded, offset, Math.min(encoded.length(), offset + 4096)).append('\n');
        }
        script.append("PIDECK_ASSETS.EOF\n");
        script.append(". \"$RUNTIME/setup-pi.sh\"\n");
        String value = script.toString();
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_INSTALL_SCRIPT_BYTES) {
            throw new IllegalStateException(
                    "Bundled runtime exceeds the safe Android command size; split the payload"
            );
        }
        return value;
    }

    /** SHA-256 of the only earlier AGENTS.default.md (v2); an unedited copy is upgraded. */
    static final String SHIPPED_AGENTS_V2_SHA256 =
            "f9f87851d06a895ea681c947bf647f3bf9315d564c0528822f7b37b90a6639c8";

    public static String fingerprint(Context context) {
        return fingerprintFromContents(readContents(context));
    }

    static String fingerprintFromContents(Map<String, byte[]> contents) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, byte[]> item : new TreeMap<>(contents).entrySet()) {
                digest.update(item.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Integer.toString(item.getValue().length).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) 0);
                digest.update(item.getValue());
            }
            StringBuilder result = new StringBuilder();
            for (byte value : digest.digest()) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String build(Context context, boolean installPackages) {
        return buildFromContents(readContents(context), installPackages);
    }

    private static LinkedHashMap<String, byte[]> readContents(Context context) {
        LinkedHashMap<String, byte[]> contents = new LinkedHashMap<>();
        for (String asset : ASSETS) {
            try (InputStream input = context.getAssets().open(asset)) {
                contents.put(asset, readBounded(input));
            } catch (IOException error) {
                throw new IllegalStateException("Missing bundled runtime asset: " + asset, error);
            }
        }
        return contents;
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            if (count > 0) output.write(buffer, 0, count);
            if (output.size() > MAX_ASSET_BYTES) throw new IOException("Runtime asset too large");
        }
        return output.toByteArray();
    }

    private static final char[] BASE85_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~"
                    .toCharArray();

    /** Encodes raw bytes in RFC 1924 Base85 matching Python's base64.b85encode/b85decode. */
    static String encodeBase85(byte[] data) {
        StringBuilder out = new StringBuilder((data.length * 5 + 3) / 4);
        char[] digits = new char[5];
        for (int offset = 0; offset < data.length; offset += 4) {
            int remaining = Math.min(4, data.length - offset);
            long word = 0L;
            for (int i = 0; i < 4; i++) {
                word = (word << 8) | (i < remaining ? (data[offset + i] & 0xFFL) : 0L);
            }
            for (int i = 4; i >= 0; i--) {
                digits[i] = BASE85_ALPHABET[(int) (word % 85L)];
                word /= 85L;
            }
            int emit = remaining == 4 ? 5 : remaining + 1;
            out.append(digits, 0, emit);
        }
        return out.toString();
    }

    // Most bytes are ASCII source. Escape every high byte as FF + its low seven bits
    // before substitution, reserving 80..FE for common tokens regardless of the Unicode
    // or binary content of the assets. Restore escapes only after expanding the table.
    private static final String[] SOURCE_TOKENS = {
            "    ", " = ", "const ", "return ", "string", "self.", "undefined", "message",
            "if (", "function ", "operation_id", "payload", "context", "error", "PIDECK_",
            " || ", " && ", "import ", "value", "process", ", ", ": ", "not ", "for ", "from ", "None",
            " => ", "await ", "async ", "command", "operationId", "\n\t",
            "\t\t", " === ", " !== ", " == ", " != ", " is ", " in ", " and ", " or ",
            "path", "request", "result", "session", "tool", "model", "text", "test", "data",
            "target", "config", "name", "output", "input", "file", "status", "response",
            "operation", "length", "true", "false", "type", "the", "str", "get", "PiDeckError",
            "raise", "dict", "def ", "event", "content", "candidate", "True", "line", "try",
            "new ", "item", "state", "let ", "else", "Any", "cwd", "read", "isinstance",
            "number", "lines", "int", "False", "null", "except", "signal", "index", "runtime",
            "child", "json", "port", "match", "replace", "export ", "only", "join", "source",
            "edit", "entry", "raw", "continue", "slice", "server", "tools", "unknown", "len",
            "trim", "mode", "session_id", "agent", "BASE", "key", "throw", "pending", "metadata",
            "Error", "push", "bridge", "call", "with ", "includes", "snapshot", "items", "size",
            "prompt", "profile", "pideck", "phase", "reason", "code", "append", "typeof ",
            "start", "sha256", "root", "messages", "part", "map", "args", "params", "action",
            "default", "detail", "directory", "stream", "warning", "cancel"
    };

    private static byte[] gzipAssets(byte[] source) {
        int escaped = 0;
        for (byte value : source) if (value < 0) escaped++;
        byte[] packed = new byte[source.length + escaped];
        boolean[] used = new boolean[256];
        int length = 0;
        for (byte value : source) {
            if (value < 0) packed[length++] = (byte) 0xff;
            packed[length++] = (byte) (value & 0x7f);
            used[value & 0x7f] = true;
        }
        int marker = 254, count = 0;
        ByteArrayOutputStream table = new ByteArrayOutputStream();
        for (String text : SOURCE_TOKENS) {
            while (marker > 0 && used[marker]) marker--;
            if (marker == 0) break;
            byte[] token = text.getBytes(StandardCharsets.UTF_8);
            int write = 0;
            for (int read = 0; read < length; ) {
                int matched = 0;
                while (matched < token.length && read + matched < length
                        && packed[read + matched] == token[matched]) matched++;
                if (matched == token.length) {
                    packed[write++] = (byte) marker;
                    read += matched;
                } else {
                    packed[write++] = packed[read++];
                }
            }
            if (write == length) continue;
            table.write(marker--);
            table.write(token.length);
            table.write(token, 0, token.length);
            count++;
            length = write;
        }
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(output) {{ def.setLevel(Deflater.BEST_COMPRESSION); }}) {
                gzip.write(count);
                table.writeTo(gzip);
                gzip.write(packed, 0, length);
            }
            return output.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("Could not compress bundled runtime asset", error);
        }
    }

    static byte[] packAssets(Map<String, byte[]> contents) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream packed = new DataOutputStream(bytes)) {
                for (Map.Entry<String, byte[]> entry : contents.entrySet()) {
                    String name = entry.getKey().startsWith("runtime/") ? entry.getKey().substring(8) : entry.getKey();
                    if (name.startsWith("/") || name.contains("..") || name.contains("\\")
                            || entry.getValue().length > MAX_ASSET_BYTES) throw new IOException("Unsafe runtime asset");
                    byte[] path = name.getBytes(StandardCharsets.UTF_8);
                    packed.writeInt(path.length);
                    packed.writeInt(entry.getValue().length);
                    packed.write(path);
                    packed.write(entry.getValue());
                }
            }
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("Could not pack runtime assets", error);
        }
    }

    private static String shellQuote(String value) {
        // Values are project-owned paths, but quote them as data to keep the generator reusable.
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}

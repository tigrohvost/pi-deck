package dev.pideck.app.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class RuntimeScriptsTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void bundleIdentityCoversPathsAndBytesIndependentOfMapOrder() {
        Map<String, byte[]> first = new LinkedHashMap<>();
        first.put("a.ts", new byte[]{1, 2});
        first.put("b.json", new byte[]{3});
        Map<String, byte[]> reordered = new LinkedHashMap<>();
        reordered.put("b.json", new byte[]{3});
        reordered.put("a.ts", new byte[]{1, 2});
        assertEquals(RuntimeAssetBundle.fingerprintFromContents(first),
                RuntimeAssetBundle.fingerprintFromContents(reordered));
        reordered.put("a.ts", new byte[]{1, 4});
        org.junit.Assert.assertNotEquals(RuntimeAssetBundle.fingerprintFromContents(first),
                RuntimeAssetBundle.fingerprintFromContents(reordered));
        reordered.remove("a.ts");
        reordered.put("renamed.ts", new byte[]{1, 2});
        org.junit.Assert.assertNotEquals(RuntimeAssetBundle.fingerprintFromContents(first),
                RuntimeAssetBundle.fingerprintFromContents(reordered));
    }

    @Test
    public void generatedBootstrapScriptsPassBashSyntaxCheck() throws Exception {
        assertBashSyntax(RuntimeScripts.probe());
        Map<String, byte[]> contents = new LinkedHashMap<>();
        contents.put("models-v2.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("compatibility.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("runtime/AGENTS.default.md", "default\n".getBytes(StandardCharsets.UTF_8));
        contents.put("runtime/pideck_runtime/__init__.py", new byte[0]);
        assertBashSyntax(RuntimeAssetBundle.buildFromContents(contents, true));
        assertBashSyntax(RuntimeAssetBundle.buildFromContents(contents, false));
    }

    @Test
    public void promptCanOnlyTravelInStdinJsonNotArgv() {
        String marker = "PIDECK_SECRET_MARKER_012345";
        List<String> arguments = List.of(RuntimeScripts.runtimeArguments("agent-once"));
        assertFalse(arguments.contains(marker));
        assertFalse(String.join(" ", arguments).contains(marker));
        assertTrue(arguments.contains("pideck_runtime.launcher"));
        assertTrue(arguments.contains("agent-once"));
    }

    @Test
    public void runBashLoadsTermuxExecBeforeStartingTheShell() {
        assertArrayEquals(
                new String[]{
                        "LD_PRELOAD=" + TermuxBridge.TERMUX_EXEC,
                        TermuxBridge.PREFIX + "/bin/bash",
                        "-s"
                },
                TermuxBridge.bashArguments()
        );
    }

    @Test
    public void runtimeArgumentsAreFixedAndRejectShellSyntax() {
        List<String> arguments = List.of(RuntimeScripts.runtimeArguments("server-start"));
        assertTrue(arguments.contains("PYTHONPATH=" + TermuxBridge.HOME + "/.pideck/runtime"));
        assertTrue(arguments.contains("PI_OFFLINE=1"));
        try {
            RuntimeScripts.runtimeArguments("server-start; id");
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unsafe command was accepted");
    }

    @Test
    public void probeReadinessUsesStrictJsonFields() {
        String ready = """
                PIDECK_LINK_OK
                {"schemaVersion":1,"ok":true,"state":"READY","layoutReady":true,
                 "runtimeContractVersion":66,
                 "versionsCompatible":true,"piVersion":"1.12.0","nodeVersion":"v24.4.1",
                 "pythonVersion":"3.13","llamaVersion":"b13159"}
                """.replace("\n ", "");
        assertTrue(RuntimeScripts.isLinkProbeOutput(ready));
        assertTrue(RuntimeScripts.isReadyProbeOutput(ready));
        String alpha32 = ready.replace("1.12.0", "0.82.1");
        assertFalse(RuntimeScripts.isReadyProbeOutput(alpha32));
        assertTrue(RuntimeScripts.canUpdateRuntimeFromProbe(alpha32));
        String migration = alpha32 + "\n[06/06] runtime self-check\n" + ready
                + "\nPIDECK_CORE_READY\n";
        assertTrue(RuntimeScripts.isReadyProbeOutput(migration));
        assertEquals("1.12.0", RuntimeScripts.finalJsonObject(migration).optString("piVersion"));
        assertFalse(RuntimeScripts.isReadyProbeOutput(ready + "\n" + alpha32));
        assertFalse(RuntimeScripts.isReadyProbeOutput(
                ready.replace("\"state\":\"READY\"", "\"state\":\"NOT_READY\"")
        ));
        assertFalse(RuntimeScripts.isReadyProbeOutput(
                ready.replace("\"runtimeContractVersion\":66", "\"runtimeContractVersion\":57")
        ));
        assertFalse(RuntimeScripts.isReadyProbeOutput(
                ready.replace("\"runtimeContractVersion\":66,", "")
        ));
        assertFalse(RuntimeScripts.isReadyProbeOutput(
                "noise {\"schemaVersion\":1,\"ok\":true,\"state\":\"READY\"}"
        ));
    }

    @Test
    public void predecessorContractCanBeUpdatedBeforeItIsReadyForTheNewAgent() {
        String previous = """
                PIDECK_LINK_OK
                {"schemaVersion":1,"ok":true,"state":"READY","layoutReady":true,
                 "runtimeContractVersion":57,"versionsCompatible":true,
                 "nodeVersion":"v26.4.0","pythonVersion":"Python 3.14.6"}
                """.replace("\n ", " ");
        assertFalse(RuntimeScripts.isReadyProbeOutput(previous));
        assertTrue(RuntimeScripts.canUpdateRuntimeFromProbe(previous));
        assertFalse(RuntimeScripts.canUpdateRuntimeFromProbe(
                previous.replace("PIDECK_LINK_OK", "")));
        assertFalse(RuntimeScripts.canUpdateRuntimeFromProbe(
                previous.replace("\"layoutReady\":true", "\"layoutReady\":false")));
        assertFalse(RuntimeScripts.canUpdateRuntimeFromProbe(
                previous.replace("\"versionsCompatible\":true", "\"versionsCompatible\":false")));
        assertFalse(RuntimeScripts.canUpdateRuntimeFromProbe(
                "PIDECK_LINK_OK\n{\"schemaVersion\":1,\"ok\":false,\"state\":\"NOT_INSTALLED\"}"));
    }

    @Test
    public void productionRuntimeContainsNoBroadKillOrFloatingDependency() throws Exception {
        String all = "";
        for (Path path : runtimeFiles()) {
            all += new String(Files.readAllBytes(path), StandardCharsets.UTF_8) + "\n";
        }
        assertFalse(all.contains("pkill"));
        assertFalse(all.contains("@latest"));
        assertFalse(all.contains("storage/downloads/PiDeck/models"));
        assertTrue(all.contains("terminate_exact"));
        assertTrue(all.contains("start_new_session=True"));
    }

    @Test
    public void installerPreservesAgentsAndPinsNpmIntegrity() throws Exception {
        Map<String, byte[]> contents = new LinkedHashMap<>();
        contents.put("models-v2.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("compatibility.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("runtime/AGENTS.default.md", "default\n".getBytes(StandardCharsets.UTF_8));
        contents.put(
                "runtime/pideck-system-prompt.ts",
                "export default function () {}\n".getBytes(StandardCharsets.UTF_8));
        String script = RuntimeAssetBundle.buildFromContents(contents, true);
        assertTrue(script.contains(". \"$RUNTIME/setup-pi.sh\""));
        String setup = new String(Files.readAllBytes(runtimeRoot().resolve("setup-pi.sh")), java.nio.charset.StandardCharsets.UTF_8);
        assertBashSyntax(setup);
        assertTrue(setup.contains(RuntimeAssetBundle.SHIPPED_AGENTS_V2_SHA256));
        String prepare = new String(Files.readAllBytes(runtimeRoot().resolve("prepare-pi.sh")), StandardCharsets.UTF_8);
        assertBashSyntax(prepare);
        assertTrue(prepare.contains("[ \"$ACTUAL_INTEGRITY\" = \"$PI_INTEGRITY\" ]"));
        assertTrue(setup.contains("if [ ! -e \"$BASE/workspace/AGENTS.md\" ]"));
        assertTrue(setup.contains("PIDECK_AGENTS_PRESERVED"));
        assertTrue(script.contains("@earendil-works/pi-coding-agent"));
        assertTrue(script.contains("1.12.0"));
        assertTrue(script.contains("PIDECK_ASSETS"));
        assertTrue(script.contains("PI_INTEGRITY="));
        assertFalse(script.contains("@latest"));
        assertFalse(script.contains("pkg install -y llama-cpp"));
        assertFalse(script.contains("python llama-cpp"));
    }

    @Test
    public void installerFallsBackWithoutReplacingTheConfiguredTermuxMirror() {
        Map<String, byte[]> contents = new LinkedHashMap<>();
        contents.put("models-v2.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("compatibility.json", "{}".getBytes(StandardCharsets.UTF_8));
        contents.put("runtime/AGENTS.default.md", "default\n".getBytes(StandardCharsets.UTF_8));

        String script = RuntimeAssetBundle.buildFromContents(contents, true);

        assertTrue(script.contains("pkg update -y"));
        assertEquals(2, script.split("nodejs npm libicu ", -1).length - 1);
        assertTrue(script.contains("dpkg-query -W libxml2"));
        assertTrue(script.contains("File has unexpected size|Hash Sum mismatch|Mirror sync in progress"));
        assertTrue(script.contains("https://packages.termux.dev/apt/termux-main"));
        assertTrue(script.contains("Dir::Etc::sourcelist=$OFFICIAL_SOURCE"));
        assertTrue(script.contains("APT::Get::List-Cleanup=0"));
        assertFalse(script.contains("termux-change-repo"));
        assertFalse(script.contains("sed -i"));
    }

    @Test
    public void failedPiPreparationKeepsThePreviousRuntime() throws Exception {
        Path home = temporary.newFolder("pi-upgrade").toPath();
        Path runtime = Files.createDirectories(home.resolve(".pideck/runtime"));
        Path manifest = Files.write(runtime.resolve("compatibility.json"), "previous".getBytes(StandardCharsets.UTF_8));
        Path entry = Files.createDirectories(runtime.resolve("bin")).resolve("pi");
        Files.createSymbolicLink(entry, Path.of("../pi/0.82.1/node_modules/.bin/pi"));
        String script = RuntimeAssetBundle.buildFromContents(Map.of(
                "runtime/prepare-pi.sh", "exit 32".getBytes(StandardCharsets.UTF_8),
                "compatibility.json", "new".getBytes(StandardCharsets.UTF_8)
        ), false);
        ProcessBuilder command = new ProcessBuilder("bash", "-s").redirectErrorStream(true);
        command.environment().put("HOME", home.toString());
        Process process = command.start();
        // Exercise the embedded decoder and failing preflight without npm, Node, or jq.
        String shell = "node() { exit 90; }; npm() { exit 90; }; jq() { exit 90; }\n"
                + "python() { command python3 \"$@\"; }\n" + script;
        process.getOutputStream().write(shell
                .getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 32, process.waitFor());
        assertEquals("previous", new String(Files.readAllBytes(manifest), StandardCharsets.UTF_8));
        assertEquals(Path.of("../pi/0.82.1/node_modules/.bin/pi"), Files.readSymbolicLink(entry));
    }

    @Test
    public void productionInstallerFitsBinderAndUsesCompressedAssets() throws Exception {
        Map<String, byte[]> contents = new LinkedHashMap<>();
        Path assets = runtimeRoot().getParent();
        for (String relative : RuntimeAssetBundle.installedAssets()) {
            contents.put(relative, Files.readAllBytes(assets.resolve(relative)));
        }

        String script = RuntimeAssetBundle.buildFromContents(contents, true);
        assertTrue(script.contains("gzip.decompress"));
        int size = script.getBytes(StandardCharsets.UTF_8).length;
        assertTrue("Installer has less than 1 KiB of headroom at " + size + " bytes",
                size <= RuntimeAssetBundle.MAX_INSTALL_SCRIPT_BYTES - 1024);
        assertBashSyntax(script);
        assertAssetRoundTrip(contents, script);
    }

    @Test
    public void installerPreservesBinaryBytesWhenChoosingASpaceMarker() throws Exception {
        Map<String, byte[]> contents = Map.of(
                "runtime/binary.bin", new byte[]{(byte) 0xff, 0, (byte) 0xfe},
                "runtime/text.txt", "    α        β     ".getBytes(StandardCharsets.UTF_8)
        );
        assertAssetRoundTrip(contents, RuntimeAssetBundle.buildFromContents(contents, false));
    }

    @Test
    public void installerEscapesEveryHighByteIncludingNewlineAndEscapeMarker() throws Exception {
        byte[] allBytes = new byte[256];
        for (int i = 0; i < allBytes.length; i++) allBytes[i] = (byte) i;
        Map<String, byte[]> contents = Map.of(
                "runtime/binary.bin", allBytes,
                "runtime/text.txt", "        spaces    ".getBytes(StandardCharsets.UTF_8)
        );
        assertAssetRoundTrip(contents, RuntimeAssetBundle.buildFromContents(contents, true));
    }

    private void assertAssetRoundTrip(Map<String, byte[]> contents, String script) throws Exception {
        // Execute the production decoder, including binary/Unicode bytes, without package installation.
        Path destination = temporary.newFolder("bundle-roundtrip").toPath();
        Files.createDirectories(destination.resolve("pideck_runtime"));
        int decodeStart = script.indexOf("python -c 'import base64,gzip");
        String endMarker = "PIDECK_ASSETS.EOF\n";
        int decodeEnd = script.indexOf(endMarker, decodeStart) + endMarker.length();
        String decode = script.substring(decodeStart, decodeEnd).replace(" --prepare-pi <<", " <<");
        Path decoder = temporary.newFile("decode-assets.sh").toPath();
        Files.write(decoder, ("python() { command python3 \"$@\"; }\n" + decode).getBytes(StandardCharsets.UTF_8));
        ProcessBuilder builder = new ProcessBuilder("bash", decoder.toString()).redirectErrorStream(true);
        builder.environment().put("RUNTIME", destination.toString());
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.waitFor());
        for (Map.Entry<String, byte[]> entry : contents.entrySet()) {
            String name = entry.getKey().replaceFirst("^runtime/", "");
            assertArrayEquals(name, entry.getValue(), Files.readAllBytes(destination.resolve(name)));
        }
    }

    @Test
    public void base85EncoderMatchesPythonForAllRemainders() throws Exception {
        for (int length : new int[]{0, 1, 2, 3, 4, 5, 6, 7, 256}) {
            byte[] input = new byte[length];
            for (int i = 0; i < length; i++) {
                input[i] = (byte) ((i * 73 + 19) & 0xFF);
            }
            String encoded = RuntimeAssetBundle.encodeBase85(input);
            assertFalse(encoded.contains("."));
            Process process = new ProcessBuilder(
                    "python3",
                    "-c",
                    "import base64,sys; sys.stdout.buffer.write(base64.b85decode(sys.argv[1].encode('ascii')))",
                    encoded
            ).start();
            byte[] decoded = process.getInputStream().readAllBytes();
            assertEquals(0, process.waitFor());
            assertArrayEquals("length=" + length, input, decoded);
        }
    }

    @Test
    public void installingTwicePreservesUserAgentsByteForByte() throws Exception {
        Path base = temporary.newFolder("pideck-home").toPath();
        Path runtime = Files.createDirectories(base.resolve("runtime"));
        Path workspace = Files.createDirectories(base.resolve("workspace"));
        Files.write(
                runtime.resolve("AGENTS.default.md"),
                "template-v1\n".getBytes(StandardCharsets.UTF_8)
        );
        runWorkspaceInstructions(base);
        assertEquals(
                "template-v1\n",
                new String(
                        Files.readAllBytes(workspace.resolve("AGENTS.md")),
                        StandardCharsets.UTF_8
                )
        );

        byte[] custom = "user-owned\u0000bytes\n".getBytes(StandardCharsets.UTF_8);
        Files.write(workspace.resolve("AGENTS.md"), custom);
        Files.write(
                runtime.resolve("AGENTS.default.md"),
                "template-v2\n".getBytes(StandardCharsets.UTF_8)
        );
        runWorkspaceInstructions(base);

        assertArrayEquals(custom, Files.readAllBytes(workspace.resolve("AGENTS.md")));
        assertEquals(
                "template-v2\n",
                new String(
                        Files.readAllBytes(workspace.resolve("AGENTS.default.md")),
                        StandardCharsets.UTF_8
                )
        );
    }

    /** The exact AGENTS.default.md v2 that earlier APKs installed into user workspaces. */
    private static final String SHIPPED_AGENTS_V2 = "<!-- PI//DECK default workspace instructions v2; user AGENTS.md is never overwritten. -->\n"
                + "\n"
                + "# PI//DECK phone workspace\n"
                + "\n"
                + "You are Pi running locally on this Android phone through Termux.\n"
                + "\n"
                + "- Work inside this workspace unless the user explicitly asks for another local path.\n"
                + "- The active PI//DECK access profile determines which tools are available.\n"
                + "- Local inference does not imply network isolation: approved shell commands may access the network.\n"
                + "- Shared phone files are under `~/storage/shared`; downloads are under `~/storage/downloads`.\n"
                + "- Preserve existing phone files. Before overwriting or deleting user data, explain the exact target.\n"
                + "- Prefer small, runnable changes and verify them locally before reporting completion.\n";

    @Test
    public void anUneditedShippedTemplateFollowsTheNewDefault() throws Exception {
        assertEquals(
                RuntimeAssetBundle.SHIPPED_AGENTS_V2_SHA256,
                sha256Hex(SHIPPED_AGENTS_V2.getBytes(StandardCharsets.UTF_8))
        );
        Path base = temporary.newFolder("pideck-upgrade").toPath();
        Path runtime = Files.createDirectories(base.resolve("runtime"));
        Path workspace = Files.createDirectories(base.resolve("workspace"));
        Files.write(runtime.resolve("AGENTS.default.md"), "template-v3\n".getBytes(StandardCharsets.UTF_8));
        Files.write(workspace.resolve("AGENTS.md"), SHIPPED_AGENTS_V2.getBytes(StandardCharsets.UTF_8));
        runWorkspaceInstructions(base);
        assertEquals(
                "template-v3\n",
                new String(Files.readAllBytes(workspace.resolve("AGENTS.md")), StandardCharsets.UTF_8)
        );

        // One edited byte makes the file the user's, and it is never touched again.
        byte[] edited = (SHIPPED_AGENTS_V2 + "- my rule\n").getBytes(StandardCharsets.UTF_8);
        Files.write(workspace.resolve("AGENTS.md"), edited);
        runWorkspaceInstructions(base);
        assertArrayEquals(edited, Files.readAllBytes(workspace.resolve("AGENTS.md")));
    }

    private static String sha256Hex(byte[] value) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte item : java.security.MessageDigest.getInstance("SHA-256").digest(value)) {
            hex.append(String.format("%02x", item));
        }
        return hex.toString();
    }

    @Test
    public void termuxSuccessCodeMinusOneIsAccepted() {
        assertTrue(new CommandResult(
                OperationId.create(), OperationKind.PROBE_RUNTIME, "ok", "", 0, -1, ""
        ).isSuccess());
        assertTrue(new CommandResult(
                OperationId.create(), OperationKind.PROBE_RUNTIME, "ok", "", 0, 0, ""
        ).isSuccess());
    }

    private static List<Path> runtimeFiles() throws IOException {
        Path root = runtimeRoot();
        try (var paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).toList();
        }
    }

    /**
     * The installer copies a hardcoded list. A Pi extension that exists in the assets but is
     * missing from that list never reaches the phone, and the bridge then refuses to start
     * with a missing-extension error. Comparing against the directory catches the omission
     * instead of relying on someone remembering to edit two places.
     */
    @Test
    public void everyBundledExtensionIsAlsoInstalled() throws Exception {
        String script = RuntimeAssetBundle.buildFromContents(
                Map.of("runtime/pideck-local-cache.ts", new byte[]{10}), true
        );
        assertFalse(script.isEmpty());
        try (var paths = Files.list(runtimeRoot())) {
            List<String> extensions = paths
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".ts"))
                    .sorted()
                    .toList();
            assertFalse(extensions.isEmpty());
            for (String name : extensions) {
                assertTrue(
                        "RuntimeAssetBundle does not install " + name,
                        RuntimeAssetBundle.installedAssets().contains("runtime/" + name)
                );
            }
        }
    }

    private static Path runtimeRoot() {
        return Files.exists(Path.of("src/main/assets/runtime"))
                ? Path.of("src/main/assets/runtime")
                : Path.of("app/src/main/assets/runtime");
    }

    private static void assertBashSyntax(String script) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("bash", "-n").start();
        process.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        int exit = process.waitFor();
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(stderr, 0, exit);
    }

    private static void runWorkspaceInstructions(Path base)
            throws IOException, InterruptedException {
        String script = "set -eu\nBASE=\"$1\"\nRUNTIME=\"$BASE/runtime\"\n"
                + new String(Files.readAllBytes(runtimeRoot().resolve("setup-pi.sh")), java.nio.charset.StandardCharsets.UTF_8).split("PI_BINARY=", 2)[0];
        Process process = new ProcessBuilder(
                "bash", "-s", base.toString()
        ).start();
        process.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        int exit = process.waitFor();
        String stderr = new String(
                process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8
        );
        assertEquals(stderr, 0, exit);
    }
}

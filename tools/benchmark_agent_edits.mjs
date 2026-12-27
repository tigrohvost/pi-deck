/** Host medians for the managed read hook and replaceAll preparation. No model or device needed.
 * Usage: node tools/benchmark_agent_edits.mjs <Pi 1.12.0 node_modules> [runtime directory]
 */
import assert from "node:assert/strict";
import { copyFileSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

if (!process.argv[2]) throw new Error("Pass the directory containing Pi's node_modules packages");
const pkg = resolve(process.argv[2], "@earendil-works/pi-coding-agent");
const runtime = process.argv[3] ?? resolve(dirname(fileURLToPath(import.meta.url)), "../app/src/main/assets/runtime");
const { createJiti } = createRequire(join(pkg, "package.json"))("jiti");
const cwd = mkdtempSync(join(pkg, "pideck-edit-bench-"));
try {
	for (const file of ["pideck-hashline-edit.ts", "pideck-permission-gate.ts"]) {
		copyFileSync(join(runtime, file), join(cwd, file));
	}
	const mod = await createJiti(import.meta.url, { moduleCache: false }).import(join(cwd, "pideck-hashline-edit.ts"));
	const hooks = new Map();
	mod.default({
		on: (name, fn) => hooks.set(name, fn),
		registerTool() {},
		getActiveTools: () => ["read", "pideck_edit_text"],
	});
	function measure(name, count, action) {
		const samples = [];
		for (let i = -4; i < count; i++) {
			hooks.get("session_start")();
			hooks.get("input")();
			const start = performance.now();
			action();
			if (i >= 0) samples.push(performance.now() - start);
		}
		samples.sort((a, b) => a - b);
		console.log(`${name} (n=${count}) median ${samples[Math.floor(count / 2)].toFixed(3)} ms`);
	}
	const path = join(cwd, "fixture.txt");
	const line = "abc".repeat(85) + "\n";
	const text = line.repeat(10).trimEnd();
	for (const mib of [1, 8]) {
		writeFileSync(path, line.repeat(mib * 4096));
		measure(`read hook, 10 lines of ${mib} MiB`, 25, () => {
			const result = hooks.get("tool_result")({
				toolName: "read", toolCallId: "read", input: { path, offset: 1, limit: 10 },
				content: [{ type: "text", text }],
			}, { cwd });
			assert.ok(result.content[0].text.includes(line.trimEnd()));
		});
	}
	const body = "abc ".repeat(1000);
	writeFileSync(path, "skip this line here\n".repeat(3999) + body);
	measure("snapshot and prepare 1000 replacements on line 4000", 13, () => {
		mod.annotateAuthoritativeRead(path, body, 4000, { explicitRange: true });
		const edits = mod.exactTextLineEdits(cwd, path, "abc", "xyz", true);
		assert.equal(edits.length, 1);
		assert.equal(edits[0].text, "xyz ".repeat(1000));
	});
} finally {
	rmSync(cwd, { recursive: true, force: true });
}

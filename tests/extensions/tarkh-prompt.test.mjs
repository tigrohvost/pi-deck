import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import install, { composeManagedPrompt } from "../../app/src/main/assets/runtime/pideck-system-prompt.ts";

const assets = new URL("../../app/src/main/assets/", import.meta.url);
const catalog = JSON.parse(readFileSync(new URL("models-v2.json", assets), "utf8"));
const digest = catalog.models.find(m => m.id === "qwen4-tarkh").artifact.sha256;
const base = readFileSync(new URL("runtime/pideck-agent-base-prompt.md", assets), "utf8").trim()
	+ "\n\n<project_context>Project rules must remain intact.</project_context>";

test("Tarkh shortens only managed guidance and preserves the project prefix", () => {
	for (const profile of ["confirm_changes", "autonomous"]) {
		const make = sha => composeManagedPrompt("agent", base, undefined, profile, sha);
		const original = make(undefined);
		assert.equal(make(digest.slice(0, -1)), original);
		const prompt = make(digest);
		assert.ok(prompt.startsWith(base + "\n\n"));
		assert.ok(prompt.length - base.length < (original.length - base.length) * 0.7);
		for (const rule of ["never repeat an identical failed call", "read shows numbered lines",
			"offset/limit", "code_nav", "unique literal oldText", "remaining work"]) assert.ok(prompt.includes(rule), rule);
		if (profile === "autonomous") {
			assert.match(prompt, /run_tests runs the exact test.*terminal result/);
			assert.doesNotMatch(prompt, /pideck_bash/);
		}
	}
});

test("confirmation mode names the approval-gated test route only", () => {
	for (const sha of [undefined, digest]) {
		for (const settings of [undefined, { mode: "append", text: "My rules." }]) {
			const text = composeManagedPrompt("agent", base, settings, "confirm_changes", sha);
			assert.match(text, /pideck_bash\(command\).*exact path.*approval.*denial stop/);
			assert.doesNotMatch(text, /run_tests/);
			if (settings) assert.ok(text.endsWith(settings.text));
		}
		const custom = { mode: "replace", text: "Project instructions only." };
		assert.equal(composeManagedPrompt("agent", base, custom, "confirm_changes", sha), custom.text);
	}
});

test("Tarkh leaves chat, read-only, custom prompts and unrecognized profiles unchanged", () => {
	for (const [mode, profile, settings] of [
		["chat", "confirm_changes"], ["agent", "read_only"], ["agent", undefined],
		["agent", "confirm_changes", { mode: "append", text: "Custom last." }],
		["agent", "autonomous", { mode: "replace", text: "Only custom." }],
	]) {
		const make = sha => composeManagedPrompt(mode, base, settings, profile, sha);
		assert.equal(make(digest), make(undefined));
	}
});

test("the Pi hook uses the launcher's pinned model for every turn", () => {
	Object.assign(process.env, { PIDECK_AGENT_MODE: "agent", PIDECK_ACCESS_PROFILE: "confirm_changes",
		PIDECK_SYSTEM_PROMPT_MODE: "default", PIDECK_MODEL_SHA256: digest });
	const hooks = {};
	install({ on: (key, fn) => { hooks[key] = fn; } });
	const expected = composeManagedPrompt("agent", base, undefined, "confirm_changes", digest);
	for (const prompt of ["Read a file", "Write a file"]) {
		assert.equal(hooks.before_agent_start({ prompt, systemPrompt: base }).systemPrompt, expected);
	}
});

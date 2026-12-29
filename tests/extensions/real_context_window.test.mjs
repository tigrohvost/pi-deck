// Run in its own Node 22.19+ test process. No Pi installation or network required.
import assert from "node:assert/strict";
import test from "node:test";
import install from "../../app/src/main/assets/runtime/pideck-context-guard.ts";

delete process.env.PIDECK_HOME; // never persist synthetic tool output
function hooks(real) {
	if (real === undefined) delete process.env.PIDECK_REAL_CONTEXT_WINDOW;
	else process.env.PIDECK_REAL_CONTEXT_WINDOW = String(real);
	const handlers = {};
	install({ on: (name, fn) => { handlers[name] = fn; } });
	return handlers;
}

const output = bytes => ({ toolCallId: "r", content: [{ type: "text", text: "x".repeat(bytes) }] });
const messages = ["a", "b", "c"].flatMap(id => [
	{ role: "assistant", content: [{ type: "toolCall", id, name: "read", arguments: { path: "x" } }] },
	{ role: "toolResult", ...output(2560), toolCallId: id },
]);

for (const [real, kib] of [[4096, 4], [8192, 8], [10240, 12], [16384, 12], [32768, 12], [65536, 12]]) {
	test(`physical window ${real} limits tool output and controls pruning`, () => {
		const h = hooks(real);
		const at = tokens => ({ getContextUsage: () => Object.freeze({ tokens, contextWindow: real + 4096 }) });
		const threshold = Math.ceil(real * 0.7);
		assert.equal(h.tool_result(output(kib * 1024), at(0)), undefined);
		assert.ok(h.tool_result(output(kib * 1024 + 1), at(0)));
		assert.equal(h.context({ messages }, at(threshold - 1)), undefined);
		const pruned = h.context({ messages }, at(threshold))?.messages;
		assert.match(pruned?.[1].content[0].text ?? "", /pruned/);
		assert.equal(pruned.at(-1), messages.at(-1));
		assert.equal(messages[1].content[0].text.length, 2560);
	});
}

test("missing usage, legacy launch and malformed values", () => {
	const small = { getContextUsage: () => ({ tokens: 0, contextWindow: 4096 }) };
	const wide = { getContextUsage: () => ({ tokens: 0, contextWindow: 8192 }) };
	const offline = { getContextUsage() { throw new Error("usage unavailable"); } };
	assert.ok(hooks(4096).tool_result(output(5000), offline));
	assert.ok(hooks(10240).tool_result(output(5000), small));
	for (const bad of [undefined, "", "4096abc", "0", "256", "-4096", "1e3"]) {
		assert.equal(hooks(bad).tool_result(output(5000), wide), undefined);
	}
});

test("M-Compact leaves headroom for a second tool round and other models keep their limits",()=>{
	const saved = process.env.PIDECK_MODEL_SHA256;
	const h=hooks("4096");
	try {
		process.env.PIDECK_MODEL_SHA256="40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";
		assert.equal(h.tool_result(output(1536),{}),undefined);
		const result=h.tool_result(output(4096),{});
		assert.ok(result.content[0].text.includes("PI//DECK"));
		assert.ok(Buffer.byteLength(result.content[0].text)<2048);
		process.env.PIDECK_MODEL_SHA256="other";
		assert.equal(h.tool_result(output(4096),{}),undefined);
	} finally {
		if (saved===undefined) delete process.env.PIDECK_MODEL_SHA256;
		else process.env.PIDECK_MODEL_SHA256=saved;
	}
});

const at = (tokens, contextWindow = 16384) => ({ getContextUsage: () => ({ tokens, contextWindow }) });
const shown = (h, request, ctx) => (h.tool_result(request, ctx) ?? request).content[0].text;
function tarkh(t) {
	const previous = process.env.PIDECK_MODEL_SHA256;
	process.env.PIDECK_MODEL_SHA256 = "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";
	t.after(() => {
		if (previous === undefined) delete process.env.PIDECK_MODEL_SHA256;
		else process.env.PIDECK_MODEL_SHA256 = previous;
	});
}

test("Qwen4 bounds the entire result, including its notice, by real input space", t => {
	tarkh(t);
	for (const [real, cap] of [[4096, 1536], [8192, 3072], [12288, 3072], [16384, 3072], [32768, 3072], [65536, 3072]]) {
		assert.equal(hooks(real).tool_result(output(cap), at(0)), undefined);
		const clipped = shown(hooks(real), output(cap + 1), at(0));
		assert.match(clipped, /PI\/\/DECK/u);
		assert.ok(Buffer.byteLength(clipped) <= cap);
		const request = { ...output(0), content: [{type: "text", text: "начало🙂".repeat(550) + "конец"}] };
		for (const available of [1300, 370, 201, 177, 119, 52, 12, 5, 1, 0, -27]) {
			const result = shown(hooks(real), request, at(real - 768 - 256 - available, real + 4096));
			assert.ok(Buffer.byteLength(result) <= Math.max(0, available));
			assert.ok(!result.includes("\uFFFD"));
			if (available >= 370) assert.match(result, /^начало.*конец.*PI\/\/DECK/su);
		}
	}
	assert.ok(Buffer.byteLength(shown(hooks(12288), output(1000), at(3000, 4096))) <= 72);
});

test("Qwen4 never increases the legacy limit from virtual or unavailable usage", t => {
	tarkh(t);
	for (const ctx of [at(null), at(NaN), at(-20), at("100"), at(0.5), {}, {getContextUsage() {throw Error();}}]) {
		assert.ok(hooks(8192).tool_result(output(1537), ctx));
	}
	assert.ok(hooks(undefined).tool_result(output(1537), at(1200, 8192)));
	assert.ok(hooks("malformed").tool_result(output(1537), at(1200, 12288)));
});

test("Qwen4 charges sibling tools against a shared budget and resets it each provider turn", t => {
	tarkh(t);
	const h = hooks(8192);
	const usage = at(8192 - 1024 - 1200);
	assert.equal(h.tool_result(output(820), usage), undefined);
	const clipped = shown(h, output(3000), usage);
	assert.ok(Buffer.byteLength(clipped) <= 380);
	assert.ok(Buffer.byteLength(shown(h, output(600), usage)) <= 380 - Buffer.byteLength(clipped));
	h.context({messages: []}, usage);
	assert.equal(h.tool_result(output(1200), usage), undefined);
});

test("Qwen4 retains original text privately, preserves images, and includes the path when it fits", async t => {
	tarkh(t);
	const {mkdtempSync, readdirSync, readFileSync, statSync, rmSync} = await import("node:fs");
	const {tmpdir} = await import("node:os");
	const {join} = await import("node:path");
	const dir = mkdtempSync(join(tmpdir(), "pideck-context-"));
	t.after(() => { delete process.env.PIDECK_HOME; rmSync(dir, {recursive:true,force:true}); });
	process.env.PIDECK_HOME = dir;
	const text = "🪴метка\n".repeat(370);
	const image = {type:"image", data:"ABCD", mimeType:"image/png"};
	const req = {toolCallId:"read-log",content:[{type:"text",text},image]};
	const folder = join(dir,"tool-results");
	for (const room of [1024, 156, 30]) {
		const result = hooks(12288).tool_result(req,at(12288 - 1024 - room));
		const files = readdirSync(folder);
		assert.equal(files.length,1);
		const path = join(folder,files[0]);
		assert.equal(readFileSync(path, "utf8"), text);
		assert.equal(statSync(path).mode & 0o777, 0o600);
		assert.equal(result.content[1],image);
		assert.ok(Buffer.byteLength(result.content[0].text) <= room);
		if (room >= 156) assert.ok(result.content[0].text.includes(path));
	}
});

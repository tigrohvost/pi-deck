import assert from "node:assert/strict";
import test from "node:test";
import install from "../../app/src/main/assets/runtime/pideck-context-guard.ts";

const read = (path, id, length) => [
	{ role: "assistant", content: [{ type: "toolCall", id, name: "read", arguments: { path } }] },
	{ role: "toolResult", toolCallId: id, content: [{ type: "text", text: "x".repeat(length) }] },
];
const duplicate = (path, length) => [...read(path, path+"1", length), ...read(path, path+"2", length)];

test("pruning charges only incremental savings, with headroom for urgent pressure", () => {
	const hooks = {};
	install({ on: (name, fn) => { hooks[name] = fn; } });
	const project = (messages, tokens=7600) => {
		const ctx = {getContextUsage: () => ({contextWindow:10000, tokens})};
		return hooks.context({messages}, ctx)?.messages ?? messages;
	};
	const first = [...duplicate("big", 5000), ...read("small","old",500)];
	const a = project(first);
	assert.match(a[1].content[0].text, /pruned/);
	const next = [...first, ...read("small","new",500)];
	const b = project(next);
	assert.deepEqual(b.slice(0,a.length), a);
	assert.equal(b[5].content[0].text.length,500);
	assert.match(project(next, 9500)[5].content[0].text, /pruned/);
	assert.equal(next[5].content[0].text.length,500);
	hooks.session_start();
	project(first);
	const later = project([...next,...duplicate("huge",6000)]);
	for (const i of [1,5,9]) assert.match(later[i].content[0].text,/pruned/);
	const branch = structuredClone(first);
	branch[1].content[0].text = "unrelated";
	assert.equal(project(branch)[1].content[0].text,"unrelated");
});

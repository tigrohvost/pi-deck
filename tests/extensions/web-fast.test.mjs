// Node 22.19+, no network. Follow the loader used in web-cache.test.mjs.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { stripTypeScriptTypes } from "node:module";
import test from "node:test";

const path = new URL("../../app/src/main/assets/runtime/pideck-web-tools.ts", import.meta.url);
const source = stripTypeScriptTypes(readFileSync(path, "utf8")).replace(
	'import { Type } from "typebox";',
	'const Type = new Proxy({}, { get: () => x => x });',
);
const data = "data:text/javascript;base64," + Buffer.from(source).toString("base64");
const exa = "https://mcp.exa.ai/mcp";
const a = "https://source.example/a", b = "https://source.example/b";
const drain = () => new Promise(resolve => setImmediate(resolve));
const good = url => new Response("<main>" + ("Текст статьи " + url.at(-1) + ". ").repeat(500) + "</main>");
const expired = () => new DOMException("time limit", "TimeoutError");
let serial = 0;

async function fixture(t) {
	const { default: register } = await import(data + "#" + ++serial);
	const hooks = {}, tools = {};
	register({ on(key, cb) { hooks[key] = cb; }, registerTool(tool) { tools[tool.name] = tool; } });
	const f = {
		calls: [], urls: [a, b], slow: b, deadline: new AbortController(),
		prompt(prompt) { hooks.before_agent_start({ prompt }); },
		run(request = "weather station", maxSources, signal) {
			return tools.web_research.execute("test", { request, maxSources }, signal);
		},
		exa() {
			const text = f.urls.map((url, i) => "Title: Page " + i + "\nURL: " + url + "\nText:\nSnippet " + i).join("\n");
			return Response.json({ id: 1, jsonrpc: "2.0", result: { content: [{ type: "text", text }] } });
		},
	};
	t.mock.timers.enable({ apis: ["setTimeout"] });
	t.mock.method(AbortSignal, "timeout", ms => {
		assert.equal(ms, 20_000);
		return f.deadline.signal;
	});
	t.mock.method(globalThis, "fetch", async (url, { signal }) => {
		f.calls.push(url);
		if (url === exa) return f.exa();
		if (url.startsWith("https://html.duckduckgo.com/")) {
			return new Response('<a class="result__a" href="' + a + '">Page A</a>');
		}
		assert.ok(f.urls.includes(url), "unexpected fallback " + url);
		if (url !== f.slow) return good(url);
		f.slowSignal = signal;
		return new Promise((resolve, reject) => {
			f.release = () => resolve(good(url));
			signal.addEventListener("abort", () => reject(signal.reason), { once: true });
		});
	});
	return f;
}

for (const slow of [a, b]) {
	test("first successful page gets a grace period, order " + slow.at(-1), async t => {
		const f = await fixture(t);
		f.slow = slow;
		const pending = f.run();
		await drain();
		t.mock.timers.tick(1499);
		assert.equal(f.slowSignal.aborted, false);
		t.mock.timers.tick(1);
		const result = await pending;
		assert.equal(f.slowSignal.aborted, true);
		assert.equal(f.deadline.signal.aborted, false);
		assert.equal(result.details.readCount, 1);
		assert.equal(result.details.partial, true);
		assert.deepEqual(result.details.sources, [{ title: "Page 0", url: a }, { title: "Page 1", url: b }]);
		assert.deepEqual(result.details.readUrls, [slow === a ? b : a]);
		assert.match(result.content[0].text, /Неполный результат/);
		assert.ok(result.content[0].text.includes("Не прочитано: " + slow));
		assert.deepEqual(f.calls, [exa, a, b]);
		f.slow = undefined;
		const retry = await f.run();
		assert.equal(retry.details.cached, false);
		assert.equal(retry.details.partial, false);
		assert.equal(retry.details.readCount, 2);
		assert.deepEqual(f.calls, [exa, a, b, exa, slow]);
		assert.equal((await f.run()).details.cached, true);
	});
}

for (const [request, maxSources, prompt] of [
	["geology", 2], ["сравни два варианта"], ["verify the report"],
	["economy", undefined, "Сверь данные с двумя независимыми источниками"],
	["confirm reported price"], ["по двум независимым источникам"],
]) {
	test("verification waits for the other source: " + (prompt ?? request), async t => {
		const f = await fixture(t);
		if (prompt) f.prompt(prompt);
		const pending = f.run(request, maxSources);
		await drain();
		t.mock.timers.tick(18_000);
		assert.equal(f.slowSignal.aborted, false);
		f.release();
		const result = await pending;
		assert.equal(result.details.readCount, 2);
		assert.equal(result.details.partial, false);
	});
}

test("the common deadline still returns an honest partial verification", async t => {
	const f = await fixture(t);
	const pending = f.run("compare accounts", 2);
	await drain();
	f.deadline.abort(expired());
	const result = await pending;
	assert.equal(result.details.partial, true);
	assert.equal(result.details.readCount, 1);
	assert.match(result.content[0].text, /1 из 2/);
	assert.match(result.content[0].text, /Истекло время ожидания/);
	assert.deepEqual(f.calls, [exa, a, b]);
	f.deadline = new AbortController();
	f.slow = undefined;
	assert.equal((await f.run("compare accounts", 2)).details.readCount, 2);
	assert.deepEqual(f.calls, [exa, a, b, exa, b]);
});

test("caller timeout never becomes partial success and caches no sibling", async t => {
	const f = await fixture(t);
	const caller = new AbortController();
	const pending = f.run(undefined, undefined, caller.signal);
	await drain();
	caller.abort(expired());
	await assert.rejects(pending, { name: "TimeoutError" });
	f.slow = undefined;
	await f.run();
	assert.deepEqual(f.calls, [exa, a, b, exa, a, b]);
});

test("fragment duplicates are skipped before selection, query strings stay distinct", async t => {
	const f = await fixture(t);
	f.slow = undefined;
	const url = a + "?doc=2";
	f.urls = [a, a, a + "#part", url];
	const result = await f.run("Текст статьи", 2);
	assert.deepEqual(f.calls, [exa, a, url]);
	assert.equal(result.details.resultCount, 2);
	assert.equal(result.details.readCount, 2);
	const bytes = Buffer.from(result.content[0].text);
	assert.ok(bytes.length > 3072);
	assert.ok(bytes.subarray(0, 1024).includes("URL: " + a + "\n"));
	assert.ok(bytes.subarray(0, 1024).includes("URL: " + url + "\n"));
});

test("one unique hit cannot satisfy explicit two-source verification, even after a cached lookup", async t => {
	const f = await fixture(t);
	f.urls = [a,a];
	await f.run();
	const result = await f.run("weather station", 2);
	assert.equal(result.details.partial, true);
	assert.equal(result.details.readCount, 1);
	assert.equal(result.details.attemptedCount, 1);
	assert.match(result.content[0].text, /1 из 2/);
	f.urls = [a,b];
	f.slow = undefined;
	assert.equal((await f.run("weather station", 2)).details.readCount, 2);
	assert.deepEqual(f.calls, [exa, a, exa, exa, b]);
});

for (const reply of [{ error: { code: -32603, message: "error" } }, { result: { isError: true } }]) {
	test("complete Exa " + Object.keys(reply)[0] + " error releases SSE before EOF", async t => {
		const f = await fixture(t);
		let cancelled = false;
		const frame = id => "data: " + JSON.stringify({ jsonrpc: "2.0", id, ...reply }) + "\n\n";
		let stream;
		f.exa = () => new Response(new ReadableStream({
			start(c) { stream = c; c.enqueue(Buffer.from(frame(2) + frame(1).slice(0,-1))); },
			cancel() { cancelled = true; },
		}), { headers: { "content-type": "text/event-stream" } });
		const pending = f.run();
		await drain();
		assert.deepEqual(f.calls, [exa]);
		stream.enqueue(Buffer.from("\n"));
		await drain();
		assert.equal(cancelled, true);
		assert.equal((await pending).details.provider, "DuckDuckGo");
		assert.equal(f.calls.length, 3);
	});
}

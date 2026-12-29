// Run from the repository root with Node 22.19 or later. No npm dependencies.
// node tests/extensions/web-cache.test.mjs [path/to/pideck-web-tools.ts] [--probe]
import { readFileSync } from "node:fs";
import { stripTypeScriptTypes } from "node:module";
import test from "node:test";
import assert from "node:assert/strict";

const source = process.argv.slice(2).find((arg) => !arg.startsWith("--"))
	?? "app/src/main/assets/runtime/pideck-web-tools.ts";
const js = stripTypeScriptTypes(readFileSync(source, "utf8")).replace(
	'import { Type } from "typebox";',
	"const Type = new Proxy({}, { get: () => x => x });",
);
const encoded = Buffer.from(js).toString("base64");
const exa = "https://mcp.exa.ai/mcp";
const a = "https://site.example/a", b = "https://site.example/b";
const jina = (url) => "https://r.jina.ai/" + url;
const good = () => new Response("<main>Alpha is a long paragraph with more than forty characters.\n\n"
	+ "Beta is a different paragraph with more than forty characters.</main>");
const failed = () => new Response("", { status: 503 });
let serial = 0;
globalThis.fetch = () => { throw Error("External requests are disabled"); };

async function fixture(pages = [a, b]) {
	const { default: register } = await import("data:text/javascript;base64," + encoded + "#" + ++serial);
	let tool;
	register({ registerTool(def) { if (def.name === "web_research") tool = def; } });
	assert.ok(tool);
	const f = {
		calls: [],
		page: good,
		run(request, signal) { return tool.execute("unit", { request, maxSources: 2 }, signal); },
		count(url) { return f.calls.filter((v) => v === url).length; },
	};
	globalThis.fetch = async (url, opts) => {
		f.calls.push(url);
		if (url !== exa) return f.page(url, opts.signal);
		const text = pages.map((u, i) => "Title: Page " + i + "\nURL: " + u + "\nText:\nSnippet " + i).join("\n");
		return Response.json({ result: { content: [{ type: "text", text }] } });
	};
	return f;
}

if (process.argv.includes("--probe")) {
	const f = await fixture();
	f.page = failed;
	const first = await f.run("503");
	const retry = await f.run("503");
	const g = await fixture([a]);
	for (const request of ["alpha", "beta", a]) await g.run(request);
	console.log(JSON.stringify({
		readCount503: first.details.readCount, cachedRetry503: retry.details.cached,
		totalRequests503TwoAttempts: f.calls.length,
		requestsTwoQueriesAndUrl: g.calls.length, pageFetches: g.count(a),
	}));
	process.exit(0);
}

test("two HTTP 503s leave only snippets and allow a fresh retry", async () => {
	const f = await fixture();
	f.page = failed;
	const first = await f.run("query");
	assert.equal(first.details.readCount, 0);
	assert.equal(first.details.attemptedCount, 2);
	assert.match(first.content[0].text, /Прочитано источников: 0 из 2/);
	assert.match(first.content[0].text, /Поисковый фрагмент: Snippet 0/);
	f.page = good;
	const next = await f.run("query");
	assert.equal(next.details.cached, false);
	assert.equal(next.details.readCount, 2);
	assert.equal(f.count(exa), 2);
	assert.equal(f.count(a), 2);
	assert.equal(f.count(b), 2);
	assert.equal((await f.run("query")).details.cached, true);
	assert.equal(f.count(exa), 2);
});

test("a partial lookup retries just the failed page after searching again", async () => {
	const f = await fixture();
	f.page = (url) => url === a ? good() : failed();
	const first = await f.run("query");
	assert.equal(first.details.readCount, 1);
	assert.equal(first.details.resultCount, 2);
	assert.match(first.content[0].text, /Прочитано источников: 1 из 2/);
	f.page = good;
	assert.equal((await f.run("query")).details.readCount, 2);
	assert.equal(f.count(a), 1);
	assert.equal(f.count(b), 2);
	assert.equal(f.count(exa), 2);
});

test("two queries and a direct read share one page but select different excerpts", async () => {
	const f = await fixture([a]);
	const alpha = await f.run("alpha");
	const beta = await f.run("beta");
	assert.match(alpha.content[0].text, /Alpha is/);
	assert.doesNotMatch(alpha.content[0].text, /Beta is/);
	assert.match(beta.content[0].text, /Beta is/);
	assert.doesNotMatch(beta.content[0].text, /Alpha is/);
	const direct = await f.run(a);
	assert.equal(direct.details.cached, true);
	assert.match(direct.content[0].text, /Alpha is[^]*Beta is/);
	assert.deepEqual(f.calls, [exa, a, exa]);
});

test("direct read feeds search, URLs with distinct query strings remain separate", async () => {
	const f = await fixture([a]);
	await f.run(a);
	await f.run("query");
	await f.run(a + "?id=1");
	await f.run(a + "?id=2");
	assert.deepEqual(f.calls, [a, exa, a + "?id=1", a + "?id=2"]);
});

test("page expiry is fixed at one minute and capacity is bounded", async (t) => {
	const f = await fixture([a]);
	let now = 1_000_000;
	t.mock.method(Date, "now", () => now);
	await f.run(a);
	now += 59_999;
	assert.equal((await f.run(a)).details.cached, true);
	now++;
	assert.equal((await f.run(a)).details.cached, false);
	for (let i = 0; i < 16; ++i) await f.run(b + i);
	assert.equal((await f.run(a)).details.cached, false);
	assert.equal(f.count(a), 3);
});

test("direct read always precedes Jina and a successful fallback is reusable", async () => {
	const f = await fixture([a]);
	f.page = (url) => url === a ? new Response("<main>short</main>") : good();
	assert.equal((await f.run(a)).details.provider, "r.jina.ai");
	await f.run("query");
	assert.deepEqual(f.calls, [a, jina(a), exa]);
});

test("failed direct and fallback reads leave no URL cache entry", async () => {
	const f = await fixture();
	f.page = failed;
	await assert.rejects(f.run(a), /503/);
	f.page = good;
	assert.equal((await f.run(a)).details.cached, false);
	assert.deepEqual(f.calls, [a, jina(a), a]);
});

test("fallback HTTP errors are not evidence or cache entries", async () => {
	const f = await fixture([a]);
	const warning = "Warning: Target URL returned error 404: Not Found";
	f.page = url => url === a ? failed() : new Response("Title: Demo\n" + warning + "\nMarkdown Content:\nError");
	await assert.rejects(f.run(a), /HTTP 404/);
	assert.equal((await f.run("query")).details.readCount, 0);
	f.page = url => url === a ? failed() : new Response("Markdown Content:\n" + warning);
	assert.equal((await f.run(a)).details.cached, false);
	assert.equal(f.count(jina(a)), 3);
});

test("pre-cancelled calls reject even on URL and query cache hits", async () => {
	const f = await fixture([a]);
	await f.run("query");
	await f.run(a);
	const before = f.calls.length;
	const cancelled = AbortSignal.abort();
	for (const request of ["query", a, "new", b]) {
		await assert.rejects(f.run(request, cancelled), { name: "AbortError" });
	}
	assert.equal(f.calls.length, before);
});

test("cancellation during direct fetch prevents fallback and cache writes", async () => {
	const f = await fixture([a]);
	const cancel = new AbortController();
	f.page = () => { cancel.abort(); return new Response("short"); };
	await assert.rejects(f.run(a, cancel.signal), { name: "AbortError" });
	assert.deepEqual(f.calls, [a]);
	f.page = good;
	assert.equal((await f.run(a)).details.cached, false);
});

test("aborted query commits neither successful sibling page nor summary", async () => {
	const f = await fixture();
	const cancel = new AbortController();
	f.page = async (url) => {
		if (url === b) {
			await new Promise((done) => setImmediate(done));
			cancel.abort();
		}
		return good();
	};
	await assert.rejects(f.run("query", cancel.signal), { name: "AbortError" });
	f.page = good;
	assert.equal((await f.run("query")).details.cached, false);
	assert.deepEqual(f.calls, [exa, a, b, exa, a, b]);
});

test("source cards distinguish page excerpts from unvisited results and failed reads", async () => {
	const other = "https://site.example/c";
	const f = await fixture([a, b, other]);
	f.page = url => url === a ? good() : failed();
	const result = await f.run("alpha");
	assert.equal(result.details.expectedCount, 2);
	assert.equal(result.details.attemptedCount, 2);
	assert.deepEqual(result.details.readUrls, [a]);
	assert.deepEqual(result.details.otherSources, [{ title: "Page 2", url: other }]);
	assert.equal(f.count(other), 0);
	assert.match(result.details.excerpts[0], /Alpha is/);
	assert.doesNotMatch(result.details.excerpts[0], /Beta is/);
	assert.equal(result.details.excerpts[1], "");
	const page = await f.run(a);
	assert.deepEqual(page.details.sources, [{ title: "", url: a }]);
	assert.match(page.details.excerpts[0], /Alpha is.*Beta is/);
	assert.equal(page.details.cached, true);
});

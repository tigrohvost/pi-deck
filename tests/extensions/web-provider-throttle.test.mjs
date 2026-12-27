// Run from the repo root with Node >= 22.19. No network or npm modules.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { stripTypeScriptTypes } from "node:module";
import test from "node:test";

const path = new URL("../../app/src/main/assets/runtime/pideck-web-tools.ts", import.meta.url);
const js = stripTypeScriptTypes(readFileSync(path, "utf8")).replace(
	'import { Type } from "typebox";',
	"const Type = new Proxy({}, { get: () => x => x });",
);
const moduleUrl = "data:text/javascript;base64," + Buffer.from(js).toString("base64");
const start = Date.UTC(2026, 11, 22, 15);
const target = "https://news.example/report";
const page = () => new Response("<main>" + "Success ".repeat(20) + "</main>");
const exa = () => Response.json({ result: { content: [
	{ type: "text", text: "Title: Report\nURL: " + target + "\nText:\nSnippet" },
] } });
const ddg = () => new Response('<a class="result__a" href="' + target + '">Report</a>');
const blocked = (status = 403, after) => new Response("", {
	status, headers: after === undefined ? {} : { "Retry-After": after },
});
const challenge = () => new Response('<form id="challenge-form" action="/anomaly.js"></form>', { status: 202 });

let serial = 0;
async function fixture(t) {
	const tools = {};
	const f = {
		now: start,
		calls: [], signals: [],
		exa: () => blocked(), ddg: challenge, page,
		run: (request = "query", signal) => tools.web_research.execute("test", { request }, signal),
		weather: () => tools.weather.execute("test", { location: "Moscow" }),
	};
	t.mock.method(Date, "now", () => f.now);
	t.mock.method(globalThis, "fetch", async (url, { signal }) => {
		f.signals.push(signal);
		const host = new URL(url).hostname;
		const role = ({
			"mcp.exa.ai": "exa", "html.duckduckgo.com": "ddg", "news.example": "page",
			"r.jina.ai": "jina", "geocoding-api.open-meteo.com": "geo", "api.open-meteo.com": "forecast",
		})[host];
		f.calls.push(role);
		assert.ok(role && f[role], "Unexpected request to " + url);
		return f[role](signal);
	});
	const { default: register } = await import(moduleUrl + "#" + ++serial);
	register({ registerTool(tool) { tools[tool.name] = tool; } });
	return f;
}

test("403 and confirmed 202 block repeated work, then the same query can succeed", async (t) => {
	const f = await fixture(t);
	await assert.rejects(f.run(), /DuckDuckGo.*202/);
	f.now += 59_999;
	await assert.rejects(f.run(), /temporarily unavailable/);
	await assert.rejects(f.run("another"), /temporarily unavailable/);
	assert.deepEqual(f.calls, ["exa", "ddg"]);
	f.now++;
	f.exa = exa;
	const result = await f.run();
	assert.equal(result.details.provider, "Exa");
	assert.equal(result.details.cached, false);
	assert.deepEqual(f.calls, ["exa", "ddg", "exa", "page"]);
});

for (const [name, header, wait] of [
	["delta seconds", "8", 8_000],
	["HTTP date", new Date(start + 180_000).toUTCString(), 180_000],
	["invalid header", "nonsense", 60_000],
]) {
	test("Exa 429 with " + name + " skips only Exa until expiry", async (t) => {
		const f = await fixture(t);
		f.exa = () => blocked(429, header);
		f.ddg = ddg;
		assert.equal((await f.run("one")).details.provider, "DuckDuckGo");
		f.exa = exa;
		f.now += wait - 1;
		assert.equal((await f.run("two")).details.provider, "DuckDuckGo");
		assert.deepEqual(f.calls.filter(x => x !== "page"), ["exa", "ddg", "ddg"]);
		f.now++;
		assert.equal((await f.run("three")).details.provider, "Exa");
	});
}

test("anomaly modal pauses DDG only; a transient Exa 503 does not pause Exa", async (t) => {
	const f = await fixture(t);
	f.exa = () => blocked(503);
	f.ddg = () => new Response("<div class='anomaly-modal__title'>Check</div>", { status: 202 });
	await assert.rejects(f.run(), /DuckDuckGo.*202/);
	await assert.rejects(f.run("other"), /DuckDuckGo/);
	f.exa = exa;
	assert.equal((await f.run()).details.provider, "Exa");
	assert.deepEqual(f.calls, ["exa", "ddg", "exa", "exa", "page"]);
});

test("ordinary 202 text or an empty result does not trigger a challenge pause", async (t) => {
	const f = await fixture(t);
	f.ddg = () => new Response("captcha, challenge-form, anomaly-modal", { status: 202 });
	await assert.rejects(f.run(), /no results/);
	f.ddg = ddg;
	assert.equal((await f.run()).details.provider, "DuckDuckGo");
	assert.deepEqual(f.calls, ["exa", "ddg", "ddg", "page"]);
});

test("provider pauses do not affect successful cache hits, direct URLs, or weather", async (t) => {
	const f = await fixture(t);
	f.exa = exa;
	await f.run("cached");
	f.exa = () => blocked();
	await assert.rejects(f.run("new"), /DuckDuckGo/);
	assert.equal((await f.run("cached")).details.cached, true);
	assert.equal((await f.run(target + "?fresh")).details.provider, "direct");
	f.geo = () => Response.json({ results: [{ name: "Moscow", latitude: 55.75, longitude: 37.6 }] });
	f.forecast = () => Response.json({ current: { temperature_2m: 2 } });
	assert.equal((await f.weather()).details.provider, "Open-Meteo");
	assert.deepEqual(f.calls, ["exa", "page", "exa", "ddg", "page", "geo", "forecast"]);
});

test("the entire search, page and rendering chain shares one 20 second deadline", async (t) => {
	const f = await fixture(t);
	let timer = new AbortController();
	const timeouts = [];
	t.mock.method(AbortSignal, "timeout", (ms) => { timeouts.push(ms); return timer.signal; });
	f.ddg = ddg;
	f.page = () => new Response("short");
	f.jina = () => { timer.abort(new DOMException("Expired", "TimeoutError")); return page(); };
	await assert.rejects(f.run("slow", new AbortController().signal), { name: "TimeoutError" });
	assert.deepEqual(f.calls, ["exa", "ddg", "page", "jina"]);
	assert.deepEqual(timeouts, [20_000]);
	assert.equal(new Set(f.signals).size, 1);
	timer = new AbortController();
	f.page = page;
	assert.equal((await f.run("slow")).details.cached, false);
	assert.deepEqual(f.calls.slice(4), ["ddg", "page"]);
});

test("cancellation at the search stage triggers no fallback or throttle", async (t) => {
	const f = await fixture(t);
	const caller = new AbortController();
	f.exa = () => { caller.abort(); return blocked(429, "900"); };
	await assert.rejects(f.run("cancel", caller.signal), { name: "AbortError" });
	f.exa = exa;
	assert.equal((await f.run("cancel")).details.provider, "Exa");
	assert.deepEqual(f.calls, ["exa", "exa", "page"]);
});

test("concurrent refusals cannot shorten a previously requested cooldown", async (t) => {
	const f = await fixture(t);
	let pending;
	f.exa = () => new Promise(resolve => { pending = resolve; });
	const delayed = f.run("slow");
	f.exa = () => blocked(429, "300");
	await assert.rejects(f.run("fast"));
	pending(blocked(429, "1"));
	await assert.rejects(delayed);
	f.now += 61_000;
	f.ddg = ddg;
	assert.equal((await f.run("retry")).details.provider, "DuckDuckGo");
	assert.deepEqual(f.calls, ["exa", "exa", "ddg", "ddg", "page"]);
});

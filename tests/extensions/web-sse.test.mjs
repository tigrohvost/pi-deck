// Run with Node 22.19+ and no npm dependencies, from the project root.
// node tests/extensions/web-sse.test.mjs [path/to/pideck-web-tools.ts] [--probe]
import { readFileSync } from "node:fs";
import { stripTypeScriptTypes } from "node:module";
import { test } from "node:test";
import assert from "node:assert/strict";
const input = process.argv.slice(2).find(arg => !arg.startsWith("--"))
  ?? "app/src/main/assets/runtime/pideck-web-tools.ts";
const js = stripTypeScriptTypes(readFileSync(input, "utf8")).replace(
  'import { Type } from "typebox";', 'const Type = new Proxy({}, {get: () => x => x});');
const source = "data:text/javascript;base64," + Buffer.from(js).toString("base64");
const exa = "https://mcp.exa.ai/mcp", page = "https://source.example/report";
const encoder = new TextEncoder();
const success = (id = 1, url = page) => ({ jsonrpc: "2.0", id, result: { content: [
  { type: "text", text: "Title: Обзор\nURL: " + url + "\nText:\nИсточник" },
] } });
const frame = (id, url) => "event: message\r\ndata: " + JSON.stringify(success(id, url)) + "\r\n\r\n";
let serial = 0;
async function setup() {
  const { default: register } = await import(source + "#" + ++serial);
  let tool;
  register({ registerTool(t) { if (t.name === "web_research") tool = t; } });
  const f = {
    calls: [], cancelled: 0, closed: 0,
    run(signal) { return tool.execute("test", { request: "пример", maxSources: 1 }, signal); },
    build() { return f.stream([encoder.encode(frame())]); },
    stream(chunks, hold = 120, headers = {}) {
      let timer;
      return new Response(new ReadableStream({
        start(c) {
          f.abort = reason => { clearTimeout(timer); c.error(reason); };
          for (const chunk of chunks) c.enqueue(chunk);
          timer = setTimeout(() => { f.closed++; c.close(); }, hold);
        },
        cancel() { clearTimeout(timer); f.cancelled++; },
      }), { headers: { "Content-Type": "text/event-stream; charset=utf-8", ...headers } });
    },
  };
  globalThis.fetch = async (url, init) => {
    f.calls.push(url);
    if (url === exa) {
      assert.equal(JSON.parse(init.body).id, 1);
      return f.build(init.signal);
    }
    if (url === page) return new Response("<main>" + "Проверенный текст страницы. ".repeat(6) + "</main>");
    if (url.startsWith("https://html.duckduckgo.com/")) return new Response("", { status: 503 });
    throw Error("No external requests allowed");
  };
  return f;
}
if (process.argv.includes("--probe")) {
  // Prime import and built-in fetch classes outside the timing window.
  new Response("");
  const calls = [], timings = [], checks = [];
  for (let i = 0; i < 5; i++) {
    const f = await setup();
    const start = performance.now();
    const response = await f.run();
    timings.push(+(performance.now() - start).toFixed(2));
    calls.push(f.calls.length);
    checks.push(f.cancelled);
    assert.equal(response.details.readCount, 1);
    assert.deepEqual(f.calls, [exa, page]);
    assert.match(response.content[0].text, /Проверенный текст/);
  }
  console.log(JSON.stringify({ mock: true, holdAfterResultMs: 120, timings,
    medianMs: [...timings].sort((a,b) => a-b)[2], calls, cancelledAfterResult: checks }));
  process.exit(0);
}
test("finishes on the matching MCP response even if the server keeps streaming", async () => {
  const f = await setup();
  const response = await f.run();
  assert.equal(response.details.readCount, 1);
  assert.deepEqual(f.calls, [exa, page]);
  assert.equal(f.cancelled, 1);
  assert.equal(f.closed, 0);
  assert.equal((await f.run()).details.cached, true);
  assert.deepEqual(f.calls, [exa, page]);
});
test("progress, malformed events and another request are skipped, even across UTF-8 and CRLF splits", async () => {
  const f = await setup();
  const prefix = ': pulse\r\n\r\ndata: {broken\n\ndata: {"jsonrpc":"2.0","method":"progress"}\n\n'
    + frame(2, "https://other.example/") + frame().replace(',"id":', ',\r\ndata: "id":');
  f.build = () => f.stream([...encoder.encode(prefix)].map(b => Uint8Array.of(b)));
  const response = await f.run();
  assert.match(response.content[0].text, /Обзор/);
  assert.deepEqual(f.calls, [exa, page]);
  assert.equal(f.cancelled, 1);
});
test("waits for the blank event boundary and aborts cleanly before fallback or cache commit", async () => {
  const f = await setup();
  const cancel = new AbortController();
  f.build = signal => {
    const stream = f.stream([encoder.encode(frame().slice(0, -2))]);
    signal.addEventListener("abort", () => f.abort(signal.reason));
    return stream;
  };
  const call = f.run(cancel.signal);
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(f.calls, [exa]);
  cancel.abort();
  await assert.rejects(call, { name: "AbortError" });
  f.build = () => Response.json(success());
  assert.equal((await f.run()).details.cached, false);
  assert.deepEqual(f.calls, [exa, exa, page]);
});
test("ordinary JSON keeps its EOF semantics", async () => {
  const f = await setup();
  f.build = () => f.stream([encoder.encode(JSON.stringify(success()))], 1, {"Content-Type": "application/json"});
  assert.equal((await f.run()).details.readCount, 1);
  assert.equal(f.closed, 1);
  assert.equal(f.cancelled, 0);
});
for (const declared of [true, false]) {
  test("oversized " + (declared ? "declared" : "streamed") + " payload is cancelled before page selection", async () => {
    const f = await setup();
    f.build = () => f.stream([encoder.encode((declared ? "" : ":".repeat(256 * 1024) + "\n") + frame())],
      120, declared ? { "Content-Length": "300000" } : {});
    await assert.rejects(f.run(), /503/);
    assert.equal(f.cancelled, 1);
    assert.equal(f.calls.length, 2);
    assert.ok(f.calls[1].startsWith("https://html.duckduckgo.com/"));
  });
}
test("foreign RPC results are ignored also at EOF", async () => {
  const f = await setup();
  f.build = () => f.stream([encoder.encode(frame(2, "https://other.example/"))], 1);
  await assert.rejects(f.run(), /503/);
  assert.equal(f.calls.length, 2);
  assert.ok(f.calls[1].startsWith("https://html.duckduckgo.com/"));
});

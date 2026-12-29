// Tarkh sends the role before progress. Stop observing on output.
import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";
import { currentTestOperation } from "./pideck-run-tests.ts";

export default function prefill(pi: ExtensionAPI) {
	const limit = Number(process.env.PIDECK_REAL_CONTEXT_WINDOW);
	if (![4096, 8192, 12288, 16384, 32768, 65536].includes(limit)) return;

	const original = globalThis.fetch;
	let request: { url: string; operationId: string; ctx: ExtensionContext } | undefined;
	let serial = 0;
	pi.on("before_provider_request", ({payload}, ctx) => {
		request = undefined;
		const p = payload as Record<string, unknown>;
		const base = ctx.model?.baseUrl;
		if (ctx.model?.provider !== "pideck" || p?.model !== "qwen4-tarkh" || p.stream !== true ||
			!base || !/^http:\/\/127\.0\.0\.1:\d+\/v1$/.test(base)) return;
		request = {url: base + "/chat/completions", operationId: currentTestOperation(ctx.cwd), ctx};
		return {...p, return_progress: true};
	});

	const observe: typeof fetch = async (input, init) => {
		const owner = request;
		if (!owner || init?.method?.toUpperCase() !== "POST" ||
			(input instanceof Request ? input.url : String(input)) !== owner.url) return original(input, init);
		const attempt = ++serial;
		const response = await original(input, init);
		if (!response.ok || !response.body || response.redirected ||
			response.headers.get("content-type")?.split(";")[0].trim().toLowerCase() !== "text/event-stream") return response;
		let tail = "", skip = false, done = false, seen = 0, size = 0;
		const decoder = new TextDecoder();
		const tap = new TransformStream<Uint8Array, Uint8Array>({
			transform(bytes, controller) {
				controller.enqueue(bytes);
				if (done || request !== owner || attempt !== serial || init.signal?.aborted) return;
				const lines = (tail + decoder.decode(bytes, {stream:true})).split("\n");
				tail = lines.pop()!;
				for (const line of lines) {
					if (skip || line.length > 256 || !line.startsWith("data: ")) { skip = false; continue; }
					try {
						const event = JSON.parse(line.slice(6));
						if (event.choices) {
							const c = event.choices[0];
							if (c?.delta?.role === "assistant" && !c.finish_reason && Object.keys(c.delta).length === 1) continue;
							done = true;
							break;
						}
						const {processed, total} = event.prompt_progress || {};
						if (!Number.isSafeInteger(total) || !Number.isSafeInteger(processed)
							|| processed <= seen || processed > total || total > limit || (size && size !== total)) continue;
						if (owner.operationId !== currentTestOperation(owner.ctx.cwd)) { done = true; break; }
						size = total;
						seen = processed;
						owner.ctx.ui.setStatus("pideck-prefill", JSON.stringify({
							operationId: owner.operationId, attempt, processed, total
						}));
					} catch { /* Diagnostics must not interrupt the original response. */ }
				}
				if (tail.length > 256) { tail = ""; skip = true; }
			}
		});
		return new Response(response.body.pipeThrough(tap), {headers: response.headers, status: response.status});
	};
	globalThis.fetch = observe;
	pi.on("session_shutdown", () => {
		request = undefined;
		if (globalThis.fetch === observe) globalThis.fetch = original;
	});
}

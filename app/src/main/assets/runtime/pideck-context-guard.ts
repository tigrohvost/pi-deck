/**
 * Keeps local tool results proportional to a phone-sized context window.
 *
 * Pi's built-ins deliberately allow up to 50 KiB, which is sensible for large hosted contexts
 * but can consume an entire 4k-10k local window. The complete text is retained in PI//DECK's
 * private runtime directory and the model receives a useful head/tail plus a path for follow-up.
 */
import { createHash } from "node:crypto";
import {
	chmodSync,
	mkdirSync,
	readdirSync,
	statSync,
	unlinkSync,
	writeFileSync,
} from "node:fs";
import { join } from "node:path";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

const DEFAULT_MAX_CONTEXT_BYTES = 12 * 1024;
const DEFAULT_MAX_CONTEXT_LINES = 400;
const RETAINED_RESULTS = 48;
const PRUNE_MIN_SAVED_BYTES = 4 * 1024;
const PRUNE_MAX_RESULTS = 24;
const NO_MATCH_MIN_AGE_MESSAGES = 6;
const MUTATING_TOOLS = new Set([
	"pideck_edit_text",
	"pideck_replace_lines",
	"edit",
	"write",
	"pideck_edit",
	"pideck_write",
]);
const PRUNABLE_ERROR_TOOLS = new Set([
	"read",
	"code_nav",
	"pideck_edit_text",
	"pideck_replace_lines",
]);
/**
 * Pruning rewrites an old prefix, which costs one full re-prefill of the conversation on a
 * recurrent model. That only pays off when the window is actually filling up.
 */
const PRUNE_PRESSURE_RATIO = 0.7;
/** Conservative bytes-per-token for mixed Cyrillic/code text when Pi has no usage yet. */
const ESTIMATED_BYTES_PER_TOKEN = 3;

export type ContextLimits = {
	maxBytes: number;
	maxLines: number;
	headBytes: number;
	tailBytes: number;
	headLines: number;
	tailLines: number;
};

/** Scales tool-result budget to the active model's context window so 4k models never overflow. */
export function contextLimitsForWindow(contextWindow?: number): ContextLimits {
	if (typeof contextWindow === "number" && Number.isFinite(contextWindow) && contextWindow > 0) {
		if (contextWindow <= 4096) {
			return {
				maxBytes: 4 * 1024,
				maxLines: 150,
				headBytes: 2560,
				tailBytes: 1024,
				headLines: 110,
				tailLines: 30,
			};
		}
		if (contextWindow <= 8192) {
			return {
				maxBytes: 8 * 1024,
				maxLines: 280,
				headBytes: 5632,
				tailBytes: 2048,
				headLines: 210,
				tailLines: 50,
			};
		}
	}
	return {
		maxBytes: DEFAULT_MAX_CONTEXT_BYTES,
		maxLines: DEFAULT_MAX_CONTEXT_LINES,
		headBytes: 8 * 1024,
		tailBytes: 3 * 1024,
		headLines: 300,
		tailLines: 60,
	};
}

/** Codepoint-safe UTF-8 head slice (never splits a multi-byte character into U+FFFD). */
export function utf8Head(value: string, maxBytes: number): string {
	const buf = Buffer.from(value, "utf8");
	if (buf.length <= maxBytes) return value;
	let end = Math.max(0, maxBytes);
	while (end > 0 && (buf[end] & 0xc0) === 0x80) end -= 1;
	return buf.subarray(0, end).toString("utf8");
}

/** Codepoint-safe UTF-8 tail slice (never splits a multi-byte character into U+FFFD). */
export function utf8Tail(value: string, maxBytes: number): string {
	const buf = Buffer.from(value, "utf8");
	if (buf.length <= maxBytes) return value;
	let start = Math.max(0, buf.length - maxBytes);
	while (start < buf.length && (buf[start] & 0xc0) === 0x80) start += 1;
	return buf.subarray(start).toString("utf8");
}

function privateResultPath(toolCallId: string, text: string): string | undefined {
	const base = process.env.PIDECK_HOME;
	if (!base) return undefined;
	try {
		const directory = join(base, "tool-results");
		mkdirSync(directory, { recursive: true, mode: 0o700 });
		chmodSync(directory, 0o700);
		const digest = createHash("sha256")
			.update(toolCallId)
			.update("\0")
			.update(text)
			.digest("hex")
			.slice(0, 20);
		const path = join(directory, `result-${digest}.txt`);
		writeFileSync(path, text, { encoding: "utf8", mode: 0o600 });
		chmodSync(path, 0o600);
		const retained = readdirSync(directory)
			.filter((name) => /^result-[0-9a-f]{20}\.txt$/.test(name))
			.map((name) => {
				const candidate = join(directory, name);
				return { candidate, modified: statSync(candidate).mtimeMs };
			})
			.sort((left, right) => right.modified - left.modified);
		for (const stale of retained.slice(RETAINED_RESULTS)) unlinkSync(stale.candidate);
		return path;
	} catch {
		return undefined;
	}
}

function compactText(value: string, limits: ContextLimits): string {
	const lines = value.split("\n");
	const lineBounded = lines.length > limits.maxLines
		? [
			...lines.slice(0, limits.headLines),
			`[... ${lines.length - limits.headLines - limits.tailLines} строк пропущено ...]`,
			...lines.slice(-limits.tailLines),
		].join("\n")
		: value;
	const bytes = Buffer.byteLength(lineBounded, "utf8");
	if (bytes <= limits.maxBytes) return lineBounded;
	const head = utf8Head(lineBounded, limits.headBytes);
	const tail = utf8Tail(lineBounded, limits.tailBytes);
	const omitted = Math.max(0, bytes - Buffer.byteLength(head, "utf8") - Buffer.byteLength(tail, "utf8"));
	return `${head}\n[... ${omitted} байт пропущено ...]\n${tail}`;
}

type UnknownRecord = Record<string, unknown>;

function record(value: unknown): UnknownRecord | undefined {
	return typeof value === "object" && value !== null && !Array.isArray(value)
		? value as UnknownRecord
		: undefined;
}

function textContent(value: unknown): string | undefined {
	if (!Array.isArray(value)) return undefined;
	const parts: string[] = [];
	for (const part of value) {
		const item = record(part);
		if (item?.type === "image") return undefined;
		if (item?.type === "text" && typeof item.text === "string") parts.push(item.text);
	}
	return parts.join("\n");
}

function normalizedPath(input: UnknownRecord): string | undefined {
	const raw = typeof input.path === "string" ? input.path.trim() : "";
	if (!raw) return undefined;
	return raw.replace(/\\/g, "/").replace(/^\.\//, "");
}

function normalizedToolKey(name: string, input: UnknownRecord): string | undefined {
	if (name === "read") {
		const path = normalizedPath(input);
		if (!path) return undefined;
		return JSON.stringify([
			"read",
			path,
			input.offset ?? null,
			input.limit ?? null,
		]);
	}
	if (name === "code_nav") {
		const query = typeof input.query === "string" ? input.query.trim() : "";
		const path = typeof input.path === "string" ? input.path.trim() : "";
		if (!query) return undefined;
		return JSON.stringify(["code_nav", query, path.replace(/\\/g, "/")]);
	}
	return undefined;
}

/**
 * Replaces only provider-facing copies of superseded reads (identical reads or reads
 * superseded after an intervening edit of the same file) and old no-match searches. Durable
 * session history and private oversized-result files remain unchanged. The transformation is
 * deterministic: when it rewrites an old prefix, pideck-local-cache observes that exact change
 * later in the request pipeline and disables recurrent-state reuse for that one request.
 */
export function pruneSupersededContext(messages: readonly unknown[]): unknown[] {
	return applyPruning(messages, pruningMarkers(messages));
}

function pruningMarkers(messages: readonly unknown[], prior?: Map<number, string>, urgent = false): Map<number, string> | undefined {
	const calls = new Map<string, { name: string; input: UnknownRecord; key?: string; path?: string }>();
	for (const message of messages) {
		const candidate = record(message);
		if (candidate?.role !== "assistant" || !Array.isArray(candidate.content)) continue;
		for (const part of candidate.content) {
			const call = record(part);
			if (
				call?.type !== "toolCall"
				|| typeof call.id !== "string"
				|| typeof call.name !== "string"
			) {
				continue;
			}
			const input = record(call.arguments) ?? {};
			calls.set(call.id, {
				name: call.name,
				input,
				key: normalizedToolKey(call.name, input),
				path: normalizedPath(input),
			});
		}
	}

	const lastSuccessful = new Map<string, { index: number; text: string }>();
	const lastEditedAt = new Map<string, number>();
	const lastTestRunAt = new Map<string, number>();
	for (let index = 0; index < messages.length; index++) {
		const message = record(messages[index]);
		if (
			message?.role !== "toolResult"
			|| typeof message.toolCallId !== "string"
		) {
			continue;
		}
		const call = calls.get(message.toolCallId);
		if (call === undefined) continue;
		if (call.name === "run_tests") {
			lastTestRunAt.set(call.path ?? ".", index);
		}
		if (message.isError === true) continue;
		if (MUTATING_TOOLS.has(call.name) && call.path !== undefined) {
			lastEditedAt.set(call.path, index);
		}
		const key = call.key;
		const text = textContent(message.content);
		if (key !== undefined && text !== undefined) lastSuccessful.set(key, { index, text });
	}

	type Candidate = { index: number; marker: string; saved: number };
	const candidates: Candidate[] = [];
	for (let index = 0; index < messages.length; index++) {
		const message = record(messages[index]);
		if (
			message?.role !== "toolResult"
			|| typeof message.toolCallId !== "string"
		) {
			continue;
		}
		const call = calls.get(message.toolCallId);
		if (call === undefined) continue;
		const text = textContent(message.content);
		if (text === undefined) continue;
		let marker: string | undefined;
		if (message.isError === true) {
			if (
				PRUNABLE_ERROR_TOOLS.has(call.name)
				&& index <= messages.length - NO_MATCH_MIN_AGE_MESSAGES
			) {
				marker = "[PI//DECK pruned: old resolved tool error output.]";
			}
		} else {
			const latest = call.key === undefined ? undefined : lastSuccessful.get(call.key);
			if (latest !== undefined && latest.index > index && latest.text === text) {
				marker = call.name === "read"
					? "[PI//DECK pruned: superseded by the later identical read result.]"
					: "[PI//DECK pruned: superseded by the later identical navigation result.]";
			} else if (
				call.name === "read"
				&& call.path !== undefined
				&& latest !== undefined
				&& latest.index > index
				&& (lastEditedAt.get(call.path) ?? -1) > index
				&& (lastEditedAt.get(call.path) ?? -1) < latest.index
			) {
				marker = "[PI//DECK pruned: pre-edit read superseded by post-edit read result.]";
			} else if (
				call.name === "run_tests"
				&& (lastTestRunAt.get(call.path ?? ".") ?? -1) > index
			) {
				marker = "[PI//DECK pruned: older run_tests output superseded by a newer test run.]";
			} else if (
				call.name === "code_nav"
				&& index <= messages.length - NO_MATCH_MIN_AGE_MESSAGES
				&& record(message.details)?.schemaVersion === 1
				&& record(message.details)?.status === "complete"
				&& record(message.details)?.truncated === false
				&& record(message.details)?.fileCandidates === 0
				&& record(message.details)?.textMatches === 0
			) {
				marker = "[PI//DECK pruned: old bounded search returned no matches.]";
			}
		}
		if (marker === undefined) continue;
		const saved = Buffer.byteLength(text, "utf8") - Buffer.byteLength(marker, "utf8");
		if (saved > 0) candidates.push({ index, marker, saved });
	}
	// Count only new savings. Charging the same 4 KiB on every request invalidates
	// a reusable prefix even when only a few extra bytes would be reclaimed.
	const selected = candidates.filter(c => !prior?.has(c.index)).slice(0, PRUNE_MAX_RESULTS - (prior?.size ?? 0));
	if (!selected.length || (!urgent && selected.reduce((n, c) => n + c.saved, 0) < PRUNE_MIN_SAVED_BYTES)) return prior;
	const markers = new Map(prior);
	for (const c of selected) markers.set(c.index, c.marker);
	return markers;
}

function applyPruning(messages: readonly unknown[], replacements?: Map<number, string>): unknown[] {
	if (!replacements) return messages as unknown[];
	return messages.map((message, index) => {
		const marker = replacements.get(index);
		if (marker === undefined) return message;
		return {
			...(record(message) ?? {}),
			content: [{ type: "text", text: marker }],
		};
	});
}

export type ContextPressureUsage = { tokens: number | null; contextWindow: number } | undefined;

/** True when the provider context is full enough that pruning is worth a cache miss. */
export function underContextPressure(usage: ContextPressureUsage, messages: readonly unknown[]): boolean {
	const window = usage?.contextWindow;
	// Without a known window keep the previous behavior: pruning is always allowed.
	if (typeof window !== "number" || !Number.isFinite(window) || window <= 0) return true;
	let tokens = usage?.tokens;
	if (typeof tokens !== "number" || !Number.isFinite(tokens)) {
		let bytes = 0;
		try {
			bytes = Buffer.byteLength(JSON.stringify(messages) ?? "", "utf8");
		} catch {
			return true;
		}
		tokens = bytes / ESTIMATED_BYTES_PER_TOKEN;
	}
	return tokens >= window * PRUNE_PRESSURE_RATIO;
}

function prefixDigest(messages: readonly unknown[]): string | undefined {
	try {
		return createHash("sha256").update(JSON.stringify(messages)).digest("hex");
	} catch {
		return undefined;
	}
}

export default function (pi: ExtensionAPI) {
	// Pi's virtual context includes its safety margin. Never expand a smaller reported window.
	const raw = process.env.PIDECK_REAL_CONTEXT_WINDOW ?? "";
	const realWindow = /^[1-9]\d*$/u.test(raw) ? Number(raw) : NaN;
	function guardUsage(context?: { getContextUsage?(): ContextPressureUsage }): ContextPressureUsage {
		let usage: ContextPressureUsage;
		try {
			usage = context?.getContextUsage?.();
		} catch {
			usage = undefined;
		}
		if (!Number.isSafeInteger(realWindow) || realWindow < 512) return usage;
		if (usage && usage.contextWindow > 0 && usage.contextWindow <= realWindow) return usage;
		return { tokens: usage?.tokens ?? null, contextWindow: realWindow };
	}

	// Parallel tool calls can report the same pre-result usage until the next provider round.
	let remaining = Infinity;
	let pruned: { count: number; digest: string; markers: Map<number, string> } | undefined;
	pi.on("session_start", () => {
		pruned = undefined;
	});
	pi.on("context", (event, context) => {
		remaining = Infinity;
		const usage = guardUsage(context);
		if (pruned && (event.messages.length < pruned.count
			|| prefixDigest(event.messages.slice(0, pruned.count)) !== pruned.digest)) pruned = undefined;
		let markers = pruned?.markers;
		if (underContextPressure(usage, event.messages)) {
			const urgent = !!markers && !!usage?.tokens && usage.tokens >= usage.contextWindow * 0.9;
			const next = pruningMarkers(event.messages, markers, urgent);
			if (next && next !== markers) {
				markers = next;
				const digest = prefixDigest(event.messages);
				pruned = digest ? { count: event.messages.length, digest, markers } : undefined;
			}
		}
		if (!markers) return undefined;
		return { messages: applyPruning(event.messages, markers) as typeof event.messages };
	});

	pi.on("tool_result", (event, context) => {
		const usage = guardUsage(context);
		const window = usage?.contextWindow;
		const limits = contextLimitsForWindow(window);
		const tarkh = process.env.PIDECK_MODEL_SHA256 ===
			"40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";
		if (tarkh) {
			const used = usage?.tokens;
			// Reserve answer + framing. One UTF-8 byte per free token bounds dense JSON too.
			const known = Number.isSafeInteger(realWindow) && realWindow >= 512
				&& window !== undefined && typeof used === "number" && Number.isSafeInteger(used) && used >= 0;
			if (known) remaining = Math.min(remaining, Math.max(0, window - used - 768 - 256));
			limits.maxBytes = Math.min(remaining, known && window >= 8192 ? 3072 : 1536);
		}
		const text = event.content
			.filter((part) => part.type === "text")
			.map((part) => part.type === "text" ? part.text : "")
			.join("\n");
		if (
			Buffer.byteLength(text, "utf8") <= limits.maxBytes
			&& text.split("\n").length <= limits.maxLines
		) {
			if (tarkh) remaining -= Buffer.byteLength(text);
			return;
		}

		const fullPath = privateResultPath(event.toolCallId, text);
		let notice = fullPath
			? `\n\n[PI//DECK сократил большой вывод. Полная версия: ${fullPath}. `
				+ "Читайте её узким диапазоном только при необходимости.]"
			: "\n\n[PI//DECK сократил большой вывод. Повторите запрос с более узким диапазоном.]";
		if (tarkh) {
			if (Buffer.byteLength(notice) > limits.maxBytes) notice = fullPath ? `\n[PI//DECK … ${fullPath}]` : "…";
			if (Buffer.byteLength(notice) > limits.maxBytes) notice = utf8Head("…", limits.maxBytes);
			limits.maxBytes -= Buffer.byteLength(notice);
			const body = Math.max(0, limits.maxBytes - 64);
			limits.tailBytes = Math.floor(body * 2 / 7);
			limits.headBytes = body - limits.tailBytes;
		}
		const visible = (tarkh && limits.maxBytes < 64 ? "" : compactText(text, limits)) + notice;
		if (tarkh) remaining -= Buffer.byteLength(visible);
		const images = event.content.filter((part) => part.type !== "text");
		return {
			content: [
				{ type: "text", text: visible },
				...images,
			],
		};
	});
}

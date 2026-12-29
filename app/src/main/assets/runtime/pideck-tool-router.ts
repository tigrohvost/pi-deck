/**
 * Starts each session with the profile's fixed core schema for prompt reuse.
 * Later tasks may append tools; they never remove or reorder the session schema. A task
 * allowlist enforces the Android access profile. Completion disables provider tool calls;
 * bounded retries and an abort guard stop a provider that ignores that instruction.
 */

import { createHash } from "node:crypto";
import { randomUUID as directReadID } from "node:crypto";
import { isIPv4 } from "node:net";
import { createAssistantMessageEventStream, getCurrentTools, type AssistantMessage } from "@earendil-works/pi-ai";
import { openAICompletionsApi } from "@earendil-works/pi-ai/compat";
import { Type } from "typebox";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";
import {
	existsSync,
	lstatSync,
	readdirSync,
	readFileSync,
	realpathSync,
} from "node:fs";
import { basename, dirname, join, relative, resolve, sep } from "node:path";

import { safeHttpUrl } from "./pideck-web-tools.ts";
import { compactBuiltinTools } from "./pideck-local-cache.ts";
import { explicitNavigationScope } from "./pideck-code-nav.ts";
import { currentReceipt } from "./pideck-run-tests.ts";
import {
	requestsExclusiveRead,
	annotateAuthoritativeRead,
	annotateReadText,
} from "./pideck-hashline-edit.ts";
import {
	APPROVAL_DENIED,
	classifyShellCommand,
	dedicatedToolForShell,
} from "./pideck-permission-gate.ts";

export type AccessProfile = "read_only" | "confirm_changes" | "autonomous";
export type AgentMode = "chat" | "agent";
export type ToolCapability = "files" | "web" | "weather" | "exact_edit";

const LOADER_TOOL = "pideck_load_tools";
export const INTERNAL_RETRY_PREFIX = "[[PI//DECK:ANSWER_RETRY]]\n";
const PREFETCH_MAX_FILES = 3;
const PREFETCH_MAX_FILE_BYTES = 4 * 1024;
const PREFETCH_MAX_TOTAL_BYTES = 6 * 1024;
const RULE_MAX_FILE_BYTES = 6 * 1024;
const RULE_MAX_TOTAL_BYTES = 12 * 1024;
const RULE_MAX_FILES = 8;
const CURSOR_RULE_MAX_FILES = 32;

type PrefetchedFile = {
	path: string;
	displayPath: string;
	annotated: string;
};

type RepoInstruction = {
	path: string;
	displayPath: string;
	content: string;
	fingerprint: string;
};

type RepoInstructionBundle = {
	content: string;
	paths: string[];
	fingerprints: string[];
};

const CORE_TOOLS: Record<AccessProfile, readonly string[]> = {
	read_only: ["read", "code_nav"],
	confirm_changes: [
		"read",
		"code_nav",
		"pideck_bash",
		"pideck_write",
		"pideck_edit_text",
	],
	autonomous: ["read", "code_nav", "bash", "write", "pideck_edit_text", "run_tests"],
};

const OPTIONAL_TOOLS: Record<AccessProfile, Record<ToolCapability, readonly string[]>> = {
	read_only: {
		files: [],
		web: ["web_research"],
		weather: ["weather"],
		exact_edit: [],
	},
	confirm_changes: {
		files: [],
		web: ["web_research"],
		weather: ["weather"],
		exact_edit: ["pideck_replace_lines", "pideck_edit"],
	},
	autonomous: {
		files: [],
		web: ["web_research"],
		weather: ["weather"],
		exact_edit: ["pideck_replace_lines", "edit"],
	},
};

const WEB_CUES = [
	"поищи в сети",
	"найди в сети",
	"посмотри в сети",
	"проверь в сети",
	"поиск в сети",
	"поищи в интернете",
	"найди в интернете",
	"посмотри в интернете",
	"проверь в интернете",
	"поиск в интернете",
	"поищи онлайн",
	"найди онлайн",
	"search the web",
	"search online",
	"browse the web",
	"look up online",
	"find online",
] as const;

const CURRENT_WEB_CUES = [
	"последние новости",
	"что произошло сегодня",
	"кто сейчас ",
	"актуальная версия",
	"текущая версия",
	"сколько сейчас стоит",
	"цена сейчас",
	"latest version",
	"latest release",
	"today's news",
	"current price",
	"who is currently ",
] as const;

const CODE_CUES = [
	"code_nav",
	"где определ",
	"найди определение",
	"найди символ",
	"найди функцию",
	"найди класс",
	"найди файл",
	"структур проекта",
	"структур репозитор",
	"stack trace",
	"стектрейс",
	"definition of",
	"find definition",
	"find the function",
	"find the class",
	"find the file",
	"project structure",
	"repository structure",
] as const;

const READ_ONLY_NAVIGATION_CUES = [
	"ничего не меняй",
	"не меняй ничего",
	"ничего не изменяй",
	"не изменяй ничего",
	"без изменений файлов",
	"только для чтения",
	"do not change anything",
	"don't change anything",
	"make no changes",
	"without changing files",
	"read-only",
] as const;

const LOCATION_ONLY_CUES = [
	"номер строки",
	"строку определения",
	"файл и строк",
	"путь и строк",
	"line number",
	"file and line",
	"path and line",
] as const;

const CONTENT_REVIEW_CUES = [
	"объясни",
	"прочитай",
	"покажи содержимое",
	"суммируй",
	"explain",
	"read the",
	"show the contents",
	"summarize",
] as const;

const SCOPED_CHANGE_CUES = [
	"не меняй другие файлы",
	"другие файлы не меняй",
	"не трогай другие файлы",
	"только в ",
	"do not change other files",
	"don't change other files",
	"change only ",
] as const;

const MUTATION_CUES = [
	"исправ",
	"переимен",
	"обнови",
	"замени",
	"почини",
	"fix ",
	"repair ",
	"rename ",
	"update ",
] as const;

const COMPLEX_LIVE_LOOKUP_CUES = [
	"затем",
	"после этого",
	"сравни",
	"проанализ",
	"подробно",
	"исследуй",
	"несколько источников",
	"составь отчёт",
	"составь отчет",
	"then ",
	"after that",
	"compare",
	"analyz",
	"in detail",
	"research",
	"multiple sources",
	"write a report",
] as const;

const WEATHER_CUES = [
	"какая погод",
	"погода в ",
	"погоду в ",
	"погоды в ",
	"погода на ",
	"погода сейчас",
	"погоду сейчас",
	"прогноз погод",
	"weather in ",
	"weather for ",
	"weather now",
	"weather right now",
	"forecast in ",
	"forecast for ",
] as const;

const LIVE_WEB_NEGATION_CUES = [
	"без поиска",
	"без интернета",
	"без сети",
	"не выходи в интернет",
	"не используй веб",
	"не используй инструмент",
	"не вызывай инструмент",
	"без инструментов",
	"не ищи",
	"не проверяй в сети",
	"не проверяй в интернете",
	"не используй интернет",
	"не используй сеть",
	"не выходи в сеть",
	"не вызывай web_research",
	"without web",
	"without searching",
	"do not search",
	"don't search",
	"don't look up",
	"do not look up",
	"offline only",
	"do not call web_research",
] as const;

const WEATHER_NEGATION_CUES = [
	"не проверяй погоду",
	"не спрашивай погоду",
	"без погоды",
	"не вызывай weather",
	"do not check weather",
	"don't check weather",
	"do not call weather",
] as const;

function unique(values: readonly string[]): string[] {
	return [...new Set(values)];
}

function configuredProfile(): AccessProfile {
	const value = process.env.PIDECK_ACCESS_PROFILE;
	if (value === "read_only" || value === "confirm_changes" || value === "autonomous") {
		return value;
	}
	throw new Error("PI//DECK tool router has no valid access profile");
}

function configuredMode(): AgentMode {
	const value = process.env.PIDECK_AGENT_MODE;
	if (value === "chat" || value === "agent") return value;
	throw new Error("PI//DECK tool router has no valid agent mode");
}

export function coreTools(profile: AccessProfile): string[] {
	return [...CORE_TOOLS[profile], LOADER_TOOL];
}

export function isReadOnlyNavigationRequest(text: string): boolean {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	return detectCapabilities(candidate).includes("files")
		&& READ_ONLY_NAVIGATION_CUES.some((cue) => candidate.includes(cue));
}

export function explicitlyRequestedSoleTool(text: string): string | undefined {
	const candidate = text
		.toLocaleLowerCase()
		.replace(/[`"']/g, "")
		.replace(/\s+/g, " ")
		.trim();
	if (requestsExclusiveRead(candidate)) return "read";
	const forbidsChanges = READ_ONLY_NAVIGATION_CUES.some((cue) =>
		candidate.includes(cue));
	const requestsOneCodeNav = [
		"одним вызовом code_nav",
		"вызови code_nav ровно один раз",
		"используй code_nav ровно один раз",
		"call code_nav exactly once",
		"use code_nav exactly once",
	].some((cue) => candidate.includes(cue));
	if (forbidsChanges && requestsOneCodeNav) return "code_nav";

	const requestsOneWebResearch = [
		"web_research ровно один раз",
		"одним вызовом web_research",
		"call web_research exactly once",
		"use web_research exactly once",
	].some((cue) => candidate.includes(cue));
	if (requestsOneWebResearch) return "web_research";

	const requestsWeatherInstead = [
		"используй weather, а не",
		"вызови weather, а не",
		"use weather, not",
		"use weather instead of",
	].some((cue) => candidate.includes(cue));
	if (requestsWeatherInstead) return "weather";

	const requestsReadOnlyFile = forbidsChanges
		&& /(?:прочитай|прочти|read)\s+\S*(?:\/|\.[a-z0-9]{1,8})(?:\s|$)/iu.test(candidate);
	return requestsReadOnlyFile ? "read" : undefined;
}

function cleanExplicitPath(value: string | undefined, quoted = false): string | undefined {
	let candidate = value?.trim();
	if (!candidate) return undefined;
	while (!quoted && candidate.length > 1 && /[.),;:!?]$/u.test(candidate)) {
		if (/(?:^|[\\/])\.{1,2}$/u.test(candidate)) break;
		candidate = candidate.slice(0, -1);
	}
	return candidate || undefined;
}

/** Finds a file path the user explicitly attached to a read request. */
export function explicitReadPath(text: string): string | undefined {
	// Ignore tool names in “use the read tool to read X”.
	const request = text.replace(
		/(?<![\p{L}\p{N}_])(?:use|call|invoke|используй|вызови)\s+(?:(?:the|инструмент)\s+)?read(?:\s+tool)?\b/giu,
		"",
	);
	const candidateAfter = (end: number, explicitFile: boolean): string | undefined => {
		const match = request.slice(end).match(
			/^\s+(?:`([^`]+)`|"([^"]+)"|'([^']+)'|«([^»]+)»|([^\s`"'«»<>]+))/u,
		);
		if (!match) return undefined;
		const quoted = match[5] === undefined;
		const candidate = cleanExplicitPath(match[1] ?? match[2] ?? match[3] ?? match[4] ?? match[5], quoted);
		if (!candidate) return undefined;
		if (!quoted && !explicitFile) {
			if (/^(?:the|a|an|tool|exactly|first|last|line|lines|первую|последнюю|строку|строки|инструмент)$/iu.test(candidate)) {
				return undefined;
			}
			// Without quotes or “file”, exclude adverbs by requiring a path-like token.
			if (!/[\\/.]/u.test(candidate) && !/^[A-Z][A-Z0-9_-]{2,}$/u.test(candidate)) {
				return undefined;
			}
		}
		return candidate;
	};
	const forFile = /(?:для\s+файла|for\s+(?:the\s+)?file)(?=\s)/giu;
	for (const match of request.matchAll(forFile)) {
		const candidate = candidateAfter(match.index + match[0].length, true);
		if (candidate) return candidate;
	}
	const direct = /(?:прочитай|прочти)(?:\s+(?:первую|последнюю)\s+строку)?(?:\s+из)?(?:\s+файл(?:а)?)?|\bread\b(?:\s+(?:the\s+)?(?:first|last)\s+line(?:\s+(?:of|from|in))?)?(?:\s+(?:the\s+)?file)?/giu;
	for (const match of request.matchAll(direct)) {
		const candidate = candidateAfter(match.index + match[0].length, /(?:file|файл|файла)$/iu.test(match[0]));
		if (candidate) return candidate;
	}
	return undefined;
}

/** Combines the user's explicit directory and file without trusting model arguments. */
export function explicitReadTarget(text: string): string | undefined {
	const requested = explicitReadPath(text);
	if (!requested) return undefined;
	if (requested.startsWith("/")) return requested;
	const scope = explicitNavigationScope(text);
	return scope ? join(scope, requested) : requested;
}

/** Lexically confines an explicit read target to Pi's current workspace. */
export function safeReadTarget(cwd: string, target: string): string | undefined {
	const root = resolve(cwd);
	const candidate = resolve(root, target);
	return candidate === root || candidate.startsWith(`${root}${sep}`)
		? candidate
		: undefined;
}

const TARKH_SHA = "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";

// Mirror Tarkh 2.4.2 build_chat_prompt for automatic tool selection.
function sortedSchema(value: unknown): string {
	if (Array.isArray(value)) return "[" + value.map(sortedSchema).join(",") + "]";
	if (value && typeof value === "object") {
		const data = value as Record<string, unknown>;
		return "{" + Object.keys(data).sort().map(key =>
			JSON.stringify(key) + ":" + sortedSchema(data[key])).join(",") + "}";
	}
	return JSON.stringify(value);
}

export function tarkhToolText(tools: unknown[]): string {
	return "\n\n# Tools\n\nYou may call one or more functions to assist with the user query.\n\n"
		+ "You are provided with function signatures within <tools></tools> XML tags:\n<tools>\n"
		+ tools.map(sortedSchema).join("\n")
		+ "\n</tools>\n\nFor each function call, return a json object with function name and arguments "
		+ "within <tool_call></tool_call> XML tags:\n<tool_call>\n"
		+ '{"name": <function-name>, "arguments": <args-json-object>}\n</tool_call>';
}

type TarkhPrefix = { system: string; text: string; names: Set<string> };

function rememberPrefix(payload: Record<string, unknown>): TarkhPrefix | undefined {
	const { messages, tools } = payload;
	// Forced choices filter schemas or add instructions specific to the first call.
	if (payload.tool_choice !== undefined && payload.tool_choice !== "auto") return;
	if (!Array.isArray(messages) || messages[0]?.role !== "system"
		|| typeof messages[0].content !== "string" || !Array.isArray(tools) || !tools.length
		|| !tools.every(t => t?.type === "function" && typeof t.function?.name === "string")) return;
	// Copy only transported schemas into system, never arguments or results.
	const text = tarkhToolText(JSON.parse(JSON.stringify(tools)));
	if (Buffer.byteLength(text) > 4096) return;
	return { system: messages[0].content, text, names: new Set(tools.map(t => t.function.name)) };
}

export function terminalPrefix(payload: Record<string, unknown>, saved?: TarkhPrefix, used?: number | null) {
	const messages = payload.messages;
	if (!saved || payload.model !== "qwen4-tarkh" || "tools" in payload || "tool_choice" in payload
		|| !Array.isArray(messages) || messages[0]?.role !== "system" || messages[0].content !== saved.system
		|| messages.at(-2)?.role !== "assistant" || messages.at(-1)?.role !== "tool") return payload;
	const calls = messages.at(-2).tool_calls;
	if (!Array.isArray(calls) || calls.length !== 1 || !saved.names.has(calls[0]?.function?.name)
		|| !calls[0].id || calls[0].id !== messages.at(-1).tool_call_id) return payload;
	// Pi estimates trailing tools and advertises a virtual window. Budget the full call/result
	// and schema in UTF-8 bytes on top of its count, leaving room for framing and the reply.
	const size = Number(process.env.PIDECK_REAL_CONTEXT_WINDOW);
	const limit = [8192, 12288, 16384, 32768, 65536].includes(size) ? size : 4096;
	const reply = payload.max_tokens ?? payload.max_completion_tokens ?? 768;
	if (typeof used !== "number" || !Number.isSafeInteger(used) || used <= 0
		|| typeof reply !== "number" || !Number.isSafeInteger(reply) || reply <= 0
		|| used + Buffer.byteLength(saved.text) + Buffer.byteLength(JSON.stringify(messages.slice(-2)))
			+ 256 + Math.max(768, reply) > limit) return payload;
	const cwd = saved.system.indexOf("\n<cwd>");
	const pos = cwd === -1 ? saved.system.length : cwd;
	const content = saved.system.slice(0, pos) + saved.text + saved.system.slice(pos);
	return { ...payload, messages: [{ ...messages[0], content }, ...messages.slice(1)] };
}

// Shorten schema prose only. Keep validation and order intact.
const MOBILE_TOOLS = new Map<string, [string, string]>([
	["read", ["Read bounded text. offset starts at line 1, limit counts lines.", "path offset limit"]],
	["code_nav", ["Find a file, symbol or exact text. Scope path to the requested workspace file/directory.", "query path"]],
	["bash", ["Workspace shell. timeout in seconds. Prefer dedicated tools.", "command timeout"]],
	["pideck_bash", ["Shell after one-time Android approval. timeout in seconds.", "command timeout"]],
	["write", ["Create or overwrite file and create missing parent directories.", "path content"]],
	["pideck_write", ["Create or overwrite file after one-time Android approval.", "path content"]],
	["pideck_edit_text", ["Replace one unique literal from a current read. replaceAll requires all matches seen.", "replaceAll"]],
	["run_tests", ["Workspace test file/dir via pytest, unittest or node --test. expr filters names.", "path expr"]],
	["web_research", ["Search or read one exact HTTP(S) URL. Use once, cite URLs. maxSources 1 for facts, 2 to verify.", "request maxSources"]],
	["pideck_load_tools", ["Enable a missing capability only if needed.", ""]],
]);

function mobileTools(payload: Record<string, unknown>): Record<string, unknown> {
	const compact = compactBuiltinTools(payload);
	if (!Array.isArray(compact.tools)) return compact;
	let changed = false;
	const tools = compact.tools.map(tool => {
		const fn = tool?.function;
		const spec = MOBILE_TOOLS.get(fn?.name);
		const properties = fn?.parameters?.properties;
		if (!spec || tool.type !== "function" || typeof fn.description !== "string"
			|| !properties || typeof properties !== "object" || Array.isArray(properties)) return tool;
		const [description, keys] = spec;
		const fields = { ...properties };
		for (const name of keys.split(" ")) {
			const field = fields[name];
			if (!field || typeof field.description !== "string" || Array.isArray(field)) continue;
			fields[name] = { ...field };
			delete fields[name].description;
		}
		const next = { ...fn, description, parameters: { ...fn.parameters, properties: fields } };
		if (JSON.stringify(next).length >= JSON.stringify(fn).length) return tool;
		changed = true;
		return { ...tool, function: next };
	});
	return changed ? { ...compact, tools } : compact;
}

export function providerPayload(
	payload: Record<string, unknown>,
	hash: string | undefined,
	finished: boolean,
	taskAllowedTools?: ReadonlySet<string>,
	oneShotTool?: string,
) {
	const result: Record<string, unknown> = { ...payload, parallel_tool_calls: false };
	if (hash === TARKH_SHA && payload.model === "qwen4-tarkh") {
		Object.assign(result, { temperature: 0.1, top_p: 0.95, top_k: 20, min_p: 0, presence_penalty: 0 });
		// Filter per request without mutating Pi’s session.
		const permitted = taskAllowedTools ?? (oneShotTool ? new Set([oneShotTool]) : undefined);
		if (permitted && Array.isArray(result.tools)) {
			result.tools = result.tools.filter((tool) => {
				const name = tool?.function?.name ?? tool?.name;
				return typeof name === "string" && permitted.has(name);
			});
		}
		// Omit the entire tool contract on the terminal step.
		if (finished || result.tool_choice === "none"
			|| (permitted && Array.isArray(result.tools) && result.tools.length === 0)) {
			delete result.tools;
			delete result.tool_choice;
		} else return mobileTools(result);
	} else if (finished) {
		result.tool_choice = "none";
	}
	return result;
}

export function prefetchLimit(hash: string | undefined, used?: number | null): number {
	if (hash !== TARKH_SHA) {
		return PREFETCH_MAX_TOTAL_BYTES;
	}
	if (typeof used === "number" && used >= 1024) return 0;
	return 2048;
}

/**
 * Reads only complete, small, explicitly named regular files without following a symlink out of
 * the workspace. A skipped file remains available through the ordinary read tool.
 */
export function boundedRepairPrefetch(
	cwd: string,
	targets: readonly string[],
	includeHashes = false,
	maxBytes = PREFETCH_MAX_TOTAL_BYTES,
): PrefetchedFile[] {
	if (!Number.isSafeInteger(maxBytes) || maxBytes <= 0) return [];
	maxBytes = Math.min(maxBytes, PREFETCH_MAX_TOTAL_BYTES);
	let root: string;
	try {
		root = realpathSync(cwd);
	} catch {
		return [];
	}
	let used = 0;
	const snapshots: PrefetchedFile[] = [];
	for (const requested of targets.slice(0, PREFETCH_MAX_FILES)) {
		const lexical = safeReadTarget(root, requested);
		if (lexical === undefined) continue;
		try {
			const state = lstatSync(lexical);
			if (!state.isFile() || state.isSymbolicLink() || state.size > PREFETCH_MAX_FILE_BYTES) {
				continue;
			}
			const actual = realpathSync(lexical);
			if (actual !== root && !actual.startsWith(`${root}${sep}`)) continue;
			const raw = readFileSync(actual);
			if (raw.includes(0) || raw.byteLength > PREFETCH_MAX_FILE_BYTES
				|| used + raw.byteLength > maxBytes) {
				continue;
			}
			const text = raw.toString("utf8");
			if (!Buffer.from(text, "utf8").equals(raw)) continue;
			const preview = annotateReadText(text, 1, includeHashes);
			const annotatedBytes = Buffer.byteLength(preview, "utf8");
			if (used + annotatedBytes > maxBytes) continue;
			const annotated = annotateAuthoritativeRead(actual, text, 1, {
				explicitRange: true,
				source: raw,
				includeHashes,
			});
			if (!/(?:^|\n)\d{1,6}(?::[0-9a-f]{8})?\|/u.test(annotated)) continue;
			used += annotatedBytes;
			snapshots.push({
				path: actual,
				displayPath: relative(root, actual) || ".",
				annotated,
			});
		} catch {
			// Fall back to managed read.
		}
	}
	return snapshots;
}

function safeWorkspaceTarget(
	cwd: string,
	target: string,
): { root: string; lexical: string; relativePath: string } | undefined {
	try {
		const root = realpathSync(cwd);
		const lexical = resolve(root, target);
		if (lexical !== root && !lexical.startsWith(`${root}${sep}`)) return undefined;
		let existing = existsSync(lexical) ? lexical : dirname(lexical);
		while (!existsSync(existing) && existing !== root) existing = dirname(existing);
		const state = lstatSync(existing);
		if (state.isSymbolicLink()) return undefined;
		const actual = realpathSync(existing);
		if (actual !== root && !actual.startsWith(`${root}${sep}`)) return undefined;
		return {
			root,
			lexical,
			relativePath: relative(root, lexical).replace(/\\/g, "/"),
		};
	} catch {
		return undefined;
	}
}

function readInstructionFile(
	root: string,
	candidate: string,
	stripFrontmatter = false,
): RepoInstruction | undefined {
	try {
		const state = lstatSync(candidate);
		if (!state.isFile() || state.isSymbolicLink() || state.size > RULE_MAX_FILE_BYTES) {
			return undefined;
		}
		const actual = realpathSync(candidate);
		if (actual !== root && !actual.startsWith(`${root}${sep}`)) return undefined;
		const raw = readFileSync(actual);
		if (raw.includes(0) || raw.length > RULE_MAX_FILE_BYTES) return undefined;
		let content = raw.toString("utf8");
		if (!Buffer.from(content, "utf8").equals(raw)) return undefined;
		if (stripFrontmatter) {
			content = content.replace(/^---\r?\n[\s\S]*?\r?\n---\r?\n/u, "");
		}
		content = content.trim();
		if (!content) return undefined;
		const displayPath = relative(root, actual).replace(/\\/g, "/") || basename(actual);
		return {
			path: actual,
			displayPath,
			content,
			fingerprint: createHash("sha256")
				.update(actual)
				.update("\0")
				.update(raw)
				.digest("hex"),
		};
	} catch {
		return undefined;
	}
}

function globPatternRegExp(pattern: string): RegExp | undefined {
	let value = pattern.trim().replace(/^['"]|['"]$/g, "").replace(/^\.\//, "");
	if (!value || value.includes("\0") || value.length > 512) return undefined;
	if (value.endsWith("/")) value += "**";
	let rendered = "^";
	for (let index = 0; index < value.length; index++) {
		const character = value[index];
		if (character === "*") {
			if (value[index + 1] === "*") {
				index += 1;
				if (value[index + 1] === "/") {
					index += 1;
					rendered += "(?:.*/)?";
				} else {
					rendered += ".*";
				}
			} else {
				rendered += "[^/]*";
			}
			continue;
		}
		if (character === "?") {
			rendered += "[^/]";
			continue;
		}
		if (character === "{") {
			const end = value.indexOf("}", index + 1);
			if (end > index + 1) {
				const alternatives = value.slice(index + 1, end).split(",");
				if (alternatives.every((item) => /^[A-Za-z0-9_.+-]+$/u.test(item))) {
					rendered += `(?:${alternatives
						.map((item) => item.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"))
						.join("|")})`;
					index = end;
					continue;
				}
			}
		}
		rendered += /[.*+^${}()|[\]\\]/u.test(character) ? `\\${character}` : character;
	}
	try {
		return new RegExp(`${rendered}$`, "u");
	} catch {
		return undefined;
	}
}

export function repoGlobMatches(pattern: string, relativePath: string): boolean {
	const matcher = globPatternRegExp(pattern);
	if (matcher === undefined) return false;
	const normalized = relativePath.replace(/\\/g, "/").replace(/^\.\//, "");
	return matcher.test(normalized)
		|| (!pattern.includes("/") && matcher.test(basename(normalized)));
}

function cursorRuleApplies(content: string, relativePath: string): boolean {
	const header = /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/u.exec(content)?.[1];
	if (header === undefined) return false;
	if (/^\s*alwaysApply\s*:\s*true\s*$/imu.test(header)) return true;
	const patterns: string[] = [];
	const lines = header.split(/\r?\n/u);
	let readingGlobs = false;
	for (const line of lines) {
		const start = /^\s*globs\s*:\s*(.*)$/u.exec(line);
		if (start !== null) {
			readingGlobs = true;
			const rest = start[1].trim().replace(/^\[|\]$/g, "");
			if (rest) {
				const quoted = [...rest.matchAll(/(['"])(.*?)\1/gu)].map((match) => match[2]);
				if (quoted.length > 0) {
					patterns.push(...quoted.filter(Boolean));
				} else {
					let depth = 0;
					let token = "";
					for (const character of `${rest},`) {
						if (character === "{") depth += 1;
						if (character === "}") depth = Math.max(0, depth - 1);
						if (character === "," && depth === 0) {
							const value = token.trim();
							if (value) patterns.push(value);
							token = "";
						} else {
							token += character;
						}
					}
				}
			}
			continue;
		}
		if (!readingGlobs) continue;
		const item = /^\s*-\s*(.+?)\s*$/u.exec(line)?.[1];
		if (item !== undefined) {
			const value = item.replace(/^['"]|['"]$/g, "");
			if (value) patterns.push(value);
			continue;
		}
		if (/^\S/u.test(line)) readingGlobs = false;
	}
	return patterns.some((pattern) => repoGlobMatches(pattern, relativePath));
}

/** Deterministically resolves only instructions applicable to one workspace path. */
export function repoInstructionsForTarget(cwd: string, target: string): RepoInstruction[] {
	const safe = safeWorkspaceTarget(cwd, target);
	if (safe === undefined) return [];
	const collected: RepoInstruction[] = [];
	const seen = new Set<string>();
	const add = (instruction: RepoInstruction | undefined) => {
		if (instruction === undefined || seen.has(instruction.path)) return;
		seen.add(instruction.path);
		collected.push(instruction);
	};

	add(readInstructionFile(
		safe.root,
		join(safe.root, ".github", "copilot-instructions.md"),
	));
	const targetDirectory = safe.lexical === safe.root ? safe.root : dirname(safe.lexical);
	const directoryPath = relative(safe.root, targetDirectory);
	let current = safe.root;
	for (const part of directoryPath.split(sep).filter(Boolean)) {
		current = join(current, part);
		add(readInstructionFile(safe.root, join(current, "AGENTS.md")));
	}

	const cursorDirectory = join(safe.root, ".cursor", "rules");
	try {
		const state = lstatSync(cursorDirectory);
		if (state.isDirectory() && !state.isSymbolicLink()) {
			const entries = readdirSync(cursorDirectory, { withFileTypes: true })
				.filter((entry) => entry.isFile() && /\.(?:md|mdc)$/iu.test(entry.name))
				.sort((left, right) => left.name.localeCompare(right.name))
				.slice(0, CURSOR_RULE_MAX_FILES);
			for (const entry of entries) {
				const candidate = join(cursorDirectory, entry.name);
				const raw = readInstructionFile(safe.root, candidate, false);
				if (raw === undefined || !cursorRuleApplies(raw.content, safe.relativePath)) continue;
				add(readInstructionFile(safe.root, candidate, true));
			}
		}
	} catch {
		// Optional directory.
	}
	return collected;
}

function repoInstructionBundle(
	cwd: string,
	targets: readonly string[],
	delivered: Set<string>,
): RepoInstructionBundle | undefined {
	const unique = new Map<string, RepoInstruction>();
	for (const target of targets) {
		for (const instruction of repoInstructionsForTarget(cwd, target)) {
			if (!delivered.has(instruction.fingerprint)) unique.set(instruction.path, instruction);
		}
	}
	let used = 0;
	const accepted: RepoInstruction[] = [];
	for (const instruction of unique.values()) {
		const bytes = Buffer.byteLength(instruction.content, "utf8");
		if (accepted.length >= RULE_MAX_FILES || used + bytes > RULE_MAX_TOTAL_BYTES) break;
		accepted.push(instruction);
		used += bytes;
	}
	if (accepted.length === 0) return undefined;
	return {
		content: [
			"PI//DECK PATH-SCOPED REPOSITORY INSTRUCTIONS. System and direct user instructions win; "
				+ "later, deeper files refine earlier repository rules for the touched path.",
			...accepted.flatMap((instruction) => [
				`--- RULE ${instruction.displayPath} ---`,
				instruction.content,
				`--- END RULE ${instruction.displayPath} ---`,
			]),
		].join("\n"),
		paths: accepted.map((instruction) => instruction.displayPath),
		fingerprints: accepted.map((instruction) => instruction.fingerprint),
	};
}

/** Extracts exact file paths named by the user, excluding the directory scope itself. */
export function explicitFilePaths(text: string): string[] {
	const matches = [...text.matchAll(
		/(?:^|[\s`"'«(])((?:\.{0,2}\/|\/)?(?:[\p{L}\p{N}_@.+-]+\/)*[\p{L}\p{N}_@+-][\p{L}\p{N}_@.+-]*\.[A-Za-z][A-Za-z0-9]{0,7})(?=$|[\s`"'»).,;:!?])/gu,
	)];
	return [...new Set(matches.map((match) => match[1])
		.filter((path) => Boolean(path) && !isMemberReference(path)))];
}

function isMemberReference(value: string): boolean {
	if (value.includes("/") || /\.(?:py|pyi|js|jsx|ts|tsx|java|kt|kts|c|h|cc|cpp|hpp|cs|go|rs|rb|php|swift|json|yaml|yml|toml|xml|md|txt|ini|cfg|conf|sh|sql)$/iu.test(value)) return false;
	return /^[A-Z][A-Za-z0-9_]*\.[a-z_][A-Za-z0-9_]*$/u.test(value);
}

export function explicitFileTargets(text: string): string[] {
	const scope = explicitNavigationScope(text);
	return explicitFilePaths(text).map((path) => {
		if (path.startsWith("/")) return path;
		return scope ? join(scope, path) : path;
	});
}

/** Resolve one local definition explicitly named as Class.member through a named Python test. */
export function relatedRepairTargets(cwd: string, text: string, targets: readonly string[]): string[] {
	const symbols = new Set([...text.matchAll(/\b([A-Z][A-Za-z0-9_]*)\.[a-z_][A-Za-z0-9_]*\b/gu)]
		.filter((match) => isMemberReference(match[0])).map((match) => match[1]));
	if (symbols.size === 0) return [...targets];
	const scoped = safeWorkspaceTarget(cwd, explicitNavigationScope(text) ?? ".");
	if (scoped === undefined) return [...targets];
	let project: string;
	try { project = realpathSync(scoped.lexical); } catch { return [...targets]; }
	const readLocal = (path: string): string | undefined => {
		const safe = safeWorkspaceTarget(cwd, path);
		if (safe === undefined) return undefined;
		try {
			const actual = realpathSync(safe.lexical);
			if (!actual.startsWith(`${project}${sep}`)) return undefined;
			const stat = lstatSync(safe.lexical);
			if (!stat.isFile() || stat.isSymbolicLink() || stat.size > PREFETCH_MAX_FILE_BYTES) return undefined;
			const raw = readFileSync(actual);
			if (raw.includes(0) || raw.length > PREFETCH_MAX_FILE_BYTES) return undefined;
			const content = raw.toString("utf8");
			return Buffer.from(content, "utf8").equals(raw) ? content : undefined;
		} catch { return undefined; }
	};
	const result = [...targets];
	for (const target of targets.slice(0, PREFETCH_MAX_FILES)) {
		if (!isTestTarget(target) || !target.endsWith(".py")) continue;
		const content = readLocal(target);
		if (content === undefined) continue;
		for (const match of content.matchAll(/^from ([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*) import ([A-Za-z_]\w*)\b/gmu)) {
			if (!symbols.has(match[2]) || result.length >= PREFETCH_MAX_FILES) continue;
			const source = join(project, ...match[1].split(".")) + ".py";
			const definition = readLocal(source);
			if (definition === undefined || !new RegExp(`^class ${match[2]}\\b`, "mu").test(definition)) continue;
			if (!result.includes(source)) result.push(source);
		}
	}
	return result;
}

/** A bounded existing-file repair can run without a general-purpose shell. */
export function isScopedRepairRequest(text: string): boolean {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	return explicitFilePaths(text).length > 0
		&& SCOPED_CHANGE_CUES.some((cue) => candidate.includes(cue))
		&& MUTATION_CUES.some((cue) => candidate.includes(cue))
		&& /(?:тест\p{L}*|pytest|\btests?\b)/iu.test(candidate);
}

function isTestTarget(path: string): boolean {
	const candidate = path.replace(/\\/g, "/").toLocaleLowerCase();
	const name = candidate.slice(candidate.lastIndexOf("/") + 1);
	return candidate.includes("/tests/") || name.startsWith("test_");
}

/** Matches a model path to a user-named target, with a safe source-file fallback. */
export function selectScopedTarget(
	requestedPath: string,
	targets: readonly string[],
	preferTest = false,
): string | undefined {
	const normalized = requestedPath.trim().replace(/\\/g, "/").replace(/^\.\//, "");
	if (normalized) {
		// Prefer the exact named file, even when it is a test.
		const exact = targets.find((target) => {
			const normalizedTarget = target.replace(/\\/g, "/");
			return normalizedTarget === normalized
				|| normalizedTarget.endsWith(`/${normalized.replace(/^\/+/, "")}`)
				|| normalizedTarget.slice(normalizedTarget.lastIndexOf("/") + 1)
					=== normalized.slice(normalized.lastIndexOf("/") + 1);
		});
		if (exact) return exact;
	}
	const eligible = targets.filter((target) => isTestTarget(target) === preferTest);
	const pool = eligible.length > 0 ? eligible : [...targets];
	return pool[0];
}

function sameFileReference(reference: string, target: string): boolean {
	const normalizedReference = reference
		.trim()
		.replace(/^["']|["']$/g, "")
		.replace(/\\/g, "/")
		.replace(/^\.\//, "");
	const normalizedTarget = target.replace(/\\/g, "/").replace(/^\.\//, "");
	if (!normalizedReference) return false;
	return normalizedReference === normalizedTarget
		|| normalizedTarget.endsWith(`/${normalizedReference.replace(/^\/+/, "")}`)
		|| normalizedReference.endsWith(`/${normalizedTarget.replace(/^\/+/, "")}`)
		|| normalizedReference.slice(normalizedReference.lastIndexOf("/") + 1)
			=== normalizedTarget.slice(normalizedTarget.lastIndexOf("/") + 1);
}

/** Remove a duplicate test path from -k, preserving filters and node IDs. */
export function normalizeScopedTestExpression(raw: string, target: string): string | undefined {
	let candidate = raw.trim();
	if (!candidate) return undefined;
	const explicitFilter = /(?:^|\s)-k\s+(.+)$/iu.exec(candidate);
	if (explicitFilter?.[1]) return explicitFilter[1].trim();
	candidate = candidate.replace(/^(?:(?:python3?|py)\s+-m\s+)?pytest\s+/iu, "").trim();
	const [pathPart, ...nodeParts] = candidate.split("::");
	const pathToken = pathPart.trim().split(/\s+/u, 1)[0] ?? "";
	if (!sameFileReference(pathToken, target)) return raw;
	const nodeExpression = nodeParts.map((part) => part.trim()).filter(Boolean).at(-1);
	return nodeExpression || undefined;
}

export function requiresExactlyOneToolCall(text: string): boolean {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	return [
		"ровно один раз",
		"одним вызовом",
		"exactly once",
		"one call",
	].some((cue) => candidate.includes(cue));
}

export function isLocationOnlyNavigationRequest(text: string): boolean {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	return isReadOnlyNavigationRequest(candidate)
		&& LOCATION_ONLY_CUES.some((cue) => candidate.includes(cue))
		&& !CONTENT_REVIEW_CUES.some((cue) => candidate.includes(cue));
}

export function taskCoreTools(profile: AccessProfile, text: string): string[] {
	const soleTool = explicitlyRequestedSoleTool(text);
	if (soleTool) return [soleTool];
	if (profile === "autonomous" && isScopedRepairRequest(text)) {
		return ["read", "pideck_edit_text", "run_tests"];
	}
	if (isLocationOnlyNavigationRequest(text)) return ["code_nav"];
	const directLookup = directLiveLookupTool(text);
	if (directLookup) return [directLookup];
	return isReadOnlyNavigationRequest(text)
		? ["read", "code_nav"]
		: coreTools(profile);
}

export function optionalCapabilities(profile: AccessProfile): ToolCapability[] {
	return (Object.keys(OPTIONAL_TOOLS[profile]) as ToolCapability[]).filter(
		(capability) => OPTIONAL_TOOLS[profile][capability].length > 0,
	);
}

// Standalone commands only. Never turn a mention, a local path or a quoted example into a query.
// Keep this grammar in sync with required_live_tools via the shared news routing cases.
export function newsQuery(text: string): string | undefined {
	if (text.length > 180 || /[\r\n]/u.test(text)) return;
	const phrase = text.trim().replace(/[ \t]+/gu, " ");
	const match = /^(?:пожалуйста,? )?(?:поищи|найди) ((?:(?:свежие|последние|актуальные) )?новости (?:про|об?|по теме) ([а-яёa-z0-9-]+(?: [а-яёa-z0-9-]+){0,9}))[.!?]?$/iu.exec(phrase);
	if (!match || /(?:^| )(?:не|без|офлайн|в|из|на|по|затем|потом|и|или|если|только|offline|without|then|and)(?: |$)/iu.test(match[2])) return;
	return match[1];
}

export function detectCapabilities(text: string): ToolCapability[] {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	const liveWebNegated = LIVE_WEB_NEGATION_CUES.some((cue) => candidate.includes(cue));
	const weatherNegated = WEATHER_NEGATION_CUES.some((cue) => candidate.includes(cue));
	if (!liveWebNegated && newsQuery(text)) return ["web"];
	const webRequested = !liveWebNegated && [...WEB_CUES, ...CURRENT_WEB_CUES]
		.some((cue) => candidate.includes(cue));
	const urlProvided = !liveWebNegated && /(?:^|\s)https?:\/\/\S+/i.test(text);
	const codeNavigationRequested = CODE_CUES.some((cue) => candidate.includes(cue));
	const weatherMentioned = /(?:^|[^\p{L}\p{N}_])(?:погод\p{L}*|weather|forecast)(?:$|[^\p{L}\p{N}_])/u
		.test(candidate);
	const weatherMetalinguistic = /(?:слов\p{L}*|термин\p{L}*|поняти\p{L}*|значени\p{L}*)\s+[«"']?погод|(?:word|term|meaning\s+of)\s+["']?(?:weather|forecast)/iu
		.test(candidate);
	const weatherRequested = !liveWebNegated && !weatherNegated && !weatherMetalinguistic && weatherMentioned && (
		webRequested || WEATHER_CUES.some((cue) => candidate.includes(cue))
	);
	const result: ToolCapability[] = [];
	if (codeNavigationRequested) result.push("files");
	if (webRequested || urlProvided) result.push("web");
	if (weatherRequested) result.push("weather");
	return result;
}

/** Only an explicit web step followed by implementation. Keep ordinary code and lookups intact. */
export function researchBeforeCode(text: string) {
	const t = text.toLowerCase().replace(/\s+/g, " ").trim();
	const order = /(?:^|[ ,.;:])(?:then|after that|затем|потом|после этого)[,: ]+/.exec(t);
	if (!order || [...LIVE_WEB_NEGATION_CUES, ...READ_ONLY_NAVIGATION_CUES].some(cue => t.includes(cue))) return;
	const first = t.slice(0, order.index).replace(/^(?:(?:please|пожалуйста|first|сначала|сперва|can you|use web_research to|используй web_research и)[,: ]+)+/, "");
	if (!WEB_CUES.some(cue => first.startsWith(cue))) return;
	const code = t.slice(order.index + order[0].length);
	if (!/(?:^|[ ,.;:])(?:write|create|implement|напиши|создай|реализуй) /.test(code)
		|| /(?:не |do not |don't |never )(?:write|create|implement|напиши|создай|реализуй|пиши|создавай|реализуй)|write (?:a |an )?(?:report|summary|essay)|напиши (?:отч[её]т|статью)/.test(code)
		|| !(/\b(?:code|function|script|program|class|module|tests?)\b|(?:^| )(?:код|функцию|скрипт|программу|класс|модуль|тесты)(?:[ .,:]|$)/.test(code)
			|| explicitFilePaths(code).some(p => /\.(?:py|ts|tsx|js|jsx|java|kt|c|cpp|go|rs|rb|php|sh|sql)$/.test(p)))) return;
	const two = /(?:\b(?:two|2) (?:\w+ ){0,2}sources\b|(?:два|двух|2) (?:[а-яё]+ ){0,2}источник)/.test(t);
	const strict = /only (?:if|after)|unless|must (?:first |be )?verif|только (?:если|после)|не (?:пиши|начинай) (?:без|пока)/.test(t);
	return { target: two ? 2 : 1, strict, urls: new Set<string>(), round: -1, ready: false, coding: false, batch: "", failed: false };
}

/** Only standalone current-data questions qualify for a single lookup. */
export function directLiveLookupTool(text: string): "web_research" | "weather" | undefined {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	if (!candidate || candidate.length > 320 || /(?:^|\s)https?:\/\/\S+/iu.test(text)) {
		return undefined;
	}
	if (explicitFilePaths(text).length > 0 || explicitNavigationScope(text) !== undefined) {
		return undefined;
	}
	const detected = detectCapabilities(text);
	if (detected.length !== 1) return undefined;
	if (
		COMPLEX_LIVE_LOOKUP_CUES.some((cue) => candidate.includes(cue))
		|| MUTATION_CUES.some((cue) => candidate.includes(cue))
		|| CODE_CUES.some((cue) => candidate.includes(cue))
	) {
		return undefined;
	}
	if (detected[0] === "web") return "web_research";
	if (detected[0] === "weather") return "weather";
	return undefined;
}

/** Hard-removes every tool when the user explicitly wants a direct, provided answer. */
export function disablesTools(text: string): boolean {
	const candidate = text.toLocaleLowerCase().replace(/\s+/g, " ").trim();
	// “No tools are installed” is descriptive.
	if (/(?:^|[.!?;,:]\s+|[—–]\s*)no tools(?:,? please)?(?:[.!;]|$)/u.test(candidate)) return true;
	const explicitForbid = [
		"не используй инструмент",
		"не вызывай инструмент",
		"без инструментов",
		"do not use tools",
		"do not use any tools",
		"don't use tools",
		"without tools",
	].some((cue) => candidate.includes(cue));
	const answerIsProvided = [
		"уже дан в этом сообщении",
		"из текста этого сообщения",
		"already given in this message",
		"from this message",
	].some((cue) => candidate.includes(cue));
	const exactOutput = [
		"верни только",
		"ответь ровно",
		"return only",
		"reply exactly",
	].some((cue) => candidate.includes(cue));
	return explicitForbid || (answerIsProvided && exactOutput);
}

export function routeInput(
	text: string,
	streamingBehavior?: "steer" | "followUp",
): {
	text: string;
	capabilities: ToolCapability[];
	additive: boolean;
	transformed: boolean;
} {
	const transformed = text.startsWith(INTERNAL_RETRY_PREFIX);
	const routedText = transformed ? text.slice(INTERNAL_RETRY_PREFIX.length) : text;
	return {
		text: routedText,
		capabilities: detectCapabilities(routedText),
		// Bridge retries retain active tools.
		additive: transformed || streamingBehavior !== undefined,
		transformed,
	};
}

// Pi still validates and executes read, the model answers.
export function directReadPath(text: string): string | undefined {
	if (text.length > 512 || /[\r\n]/u.test(text)) return;
	const request = text.trim().replace(/[ \t]+/gu, " ");
	const en = /^(?:use|call) (?:the )?read(?: tool)? exactly once(?: to|[.:,]) read (?:the )?file ([^ ]{1,192})[.;] no other tools(?:[.!]|$)(.*)$/iu;
	const ru = /^(?:используй|вызови) (?:инструмент )?read ровно один раз(?:[.:,]| и) (?:прочитай|прочти) файл ([^ ]{1,192})[.;] (?:никаких других инструментов|не используй другие инструменты)(?:[.!]|$)(.*)$/iu;
	const hit = request.match(en) ?? request.match(ru);
	if (!hit) return;
	const tail = hit[2].trim();
	const plain = /^(?:(?:briefly )?summari[sz]e (?:the file|its contents|it)|(?:return|show|print) (?:its contents|the file contents)|(?:кратко )?(?:перескажи|опиши) (?:содержимое(?: файла)?|файл)|(?:покажи|выведи|верни) содержимое(?: файла)?)[.!]?$/iu;
	if (tail && !plain.test(tail) && !/^(?:(?:if the file does not exist[,]? reply only [\p{L}\p{N}_-]{1,48}|если файла нет[,]? ответь только [\p{L}\p{N}_-]{1,48})[.!]?\s*)?(?:do not change files|не изменяй файлы|не меняй файлы)?[.!]?$/iu.test(tail)) return;
	const path = hit[1].replace(/^(?:"([^"]+)"|\x60([^\x60]+)\x60|«([^»]+)»)$/u, "$1$2$3");
	if (path.split("/").some(segment => !/^[\p{L}\p{N}_-]+(?:\.[\p{L}\p{N}_-]+)*$/u.test(segment))) return;
	return path;
}

// Match only an entire, unambiguous request.
export function simpleReadPath(text: string): string | undefined {
	if (text.length > 320 || /[\r\n]/u.test(text)) return;
	const phrase = text.trim().replace(/[ \t]+/gu, " ");
	const parts = phrase.match(/^(?:прочитай|прочти) (?:файл )?(\S{1,192}?)(?: и (?:кратко )?(?:перескажи|опиши)(?: (?:его )?содержимое)?)?[.!]?$/iu)
		?? phrase.match(/^read (?:the )?(?:file )?(\S{1,192}?)(?: and (?:briefly )?summari[sz]e(?: it| its contents)?)?[.!]?$/iu);
	if (!parts) return;
	const path = parts[1].replace(/^(?:"([^"]+)"|\x60([^\x60]+)\x60|«([^»]+)»)$/u, "$1$2$3");
	if (!/\.(?:txt|md|rst|json|toml|ya?ml|csv|py|tsx?|jsx?|java|kt|css|html|rs|go|c|cpp|h)$/iu.test(path)
		|| path.split("/").some(s => !/^[\p{L}\p{N}_-]+(?:\.[\p{L}\p{N}_-]+)*$/u.test(s))
		|| explicitReadTarget(text) !== path) return;
	return path;
}

// Exact shipped AGENTS.md versions only.
const SHIPPED_RULES = new Set([
	"43ccbee02851f28d4632e6a10232c02846cb219a918e08c4567f46b1e9fa35ee", // 0.1.1 RuntimeScripts
	"f9f87851d06a895ea681c947bf647f3bf9315d564c0528822f7b37b90a6639c8", // v2
	"ad5ac6897f38b8553382cd88817dae297b71dffc26f660622582846cb99e787f", // v3
]);

function onlyCompaction(dir: string): boolean {
	if (!lstatSync(dir).isDirectory()) return false;
	const files = readdirSync(dir);
	if (!files.length) return true;
	if (files.length !== 1 || files[0] !== "settings.json") return false;
	const file = join(dir, "settings.json");
	const st = lstatSync(file);
	if (!st.isFile() || st.size > 4096) return false;
	const conf = JSON.parse(readFileSync(file, "utf8"));
	if (!conf || Object.keys(conf).length !== 1 || typeof conf.compaction !== "object"
		|| !conf.compaction || Array.isArray(conf.compaction)) return false;
	return Object.entries(conf.compaction).every(([k, value]) =>
		k === "enabled" ? typeof value === "boolean" :
			["reserveTokens", "keepRecentTokens"].includes(k) && Number.isSafeInteger(value));
}

export function directWorkspace(cwd: string, path: string, smallExisting = false): boolean {
	const base = process.env.PIDECK_HOME;
	if (!base || !cwd || resolve(cwd) !== resolve(base, "workspace")) return false;
	try {
		if (realpathSync(cwd) !== resolve(cwd)) return false;
		const actual = join(cwd, "AGENTS.md");
		const info = lstatSync(actual);
		if (!info.isFile() || info.size > 8192
			|| !SHIPPED_RULES.has(createHash("sha256").update(readFileSync(actual)).digest("hex"))) return false;
		const parts = path.split("/");
		let dir = cwd;
		for (let i = 0; i < parts.length; ++i) {
			const piDir = join(dir, ".pi");
			if (existsSync(piDir) && !onlyCompaction(piDir)) return false;
			for (const policy of ["CLAUDE.md", ".cursorrules", ".cursor", ".github", ...(i ? ["AGENTS.md"] : [])]) {
				if (existsSync(join(dir, policy))) return false;
			}
			dir = join(dir, parts[i]);
			try {
				const item = lstatSync(dir);
				if (i === parts.length - 1) {
					if (!item.isFile() || (smallExisting && (item.size === 0 || item.size > 1024))) return false;
				} else if (!item.isDirectory()) return false;
			} catch (error) { return !smallExisting && i === parts.length - 1 && (error as NodeJS.ErrnoException).code === "ENOENT"; }
		}
		return true;
	} catch { return false; }
}

// Match the entire command. Leave ambiguous punctuation, queries and credentials to normal routing.
export function singlePage(text: string): string | undefined {
	if (text.length > 512 || /[\r\n]/u.test(text)) return;
	const phrase = text.trim().replace(/[ \t]+/gu, " ");
	const en = /^(?:please )?(?:(?:use|call) web_research exactly once to )?read (?:the page )?(\S+)(?: and (?:(?:briefly )?summari[sz]e(?: it)?|(?:reply with|return) (?:the )?title only)\.?)?(?:\.? no other tools\.?)?$/iu;
	const ru = /^(?:пожалуйста,? )?(?:(?:используй|вызови) web_research ровно один раз(?: для |(?:[.:] | и )(?:прочитай|прочти) )|(?:прочитай|прочти) )(?:страницу )?(\S+)(?: и (?:(?:кратко )?перескажи(?: её)?|(?:верни|покажи|назови) только заголовок)\.?)?(?:\.? никаких других инструментов\.?)?$/iu;
	const raw = (phrase.match(en) ?? phrase.match(ru))?.[1];
	if (!raw || !/^https:\/\/(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}(?:\/[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+)*)*\/?$/.test(raw)) return;
	const url = safeHttpUrl(raw);
	if (url && (url === raw || url === raw + "/")
		&& !/\.(?:lan|home|arpa|corp|localdomain|onion)$/.test(new URL(url).hostname)) return url;
}

// For a standalone news search, display only the search provider's structured
// headlines and URLs. Page text can contain unrelated links and instructions.
export function newsHeadlines(details: unknown): string | undefined {
	const data = details as { mode?: string; sources?: { title: string; url: string }[]; readUrls?: string[]; cached?: boolean } | undefined;
	if (data?.mode !== "query" || !Array.isArray(data.sources) || !Array.isArray(data.readUrls)) return;
	const results: string[] = [];
	for (const item of data.sources.slice(0, 2)) {
		if (typeof item?.url !== "string" || item.url.length > 2000 || typeof item.title !== "string") continue;
		const url = safeHttpUrl(item.url);
		if (!url || new URL(url).username || new URL(url).password) continue;
		const title = item.title.slice(0, 220).replace(/[\p{C}<>\[\]*\x60]/gu, " ").replace(/\s+/gu, " ").trim();
		const label = title && !/https?:\/\//iu.test(title) ? "«" + title + "»" : new URL(url).hostname;
		const status = data.readUrls.includes(item.url) ? "Страница прочитана" : "Только заголовок из поиска";
		results.push(label + "\n" + status + "\n" + url);
	}
	if (results.length) return (data.cached ? "Недавние результаты поиска" : "Результаты поиска") + "\n\n" + results.join("\n\n");
}

const PING = "pideck_ping";

/** A standalone request names one host. Never copy options or shell text into the tool. */
export function pingTarget(text: string): string | undefined {
	if (text.length > 320 || /[\r\n]/.test(text)) return;
	const match = /^(?:пожалуйста,? +|please +)?(?:(?:сделай |выполни |проверь )?пинг(?: до)?|(?:(?:по|про)?пингуй|пингани)(?: до)?|ping(?: to)?) +([^ ]+?)[.!?]?$/u
		.exec(text.trim().toLowerCase());
	if (!match) return;
	const host = match[1];
	if (/^(?:яндекса?|yandex)$/.test(host)) return "yandex.ru";
	if (host.length <= 253 && (isIPv4(host)
		|| /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(host))) return host;
}

function installDirectTools(pi: ExtensionAPI, allowedPath: (simple: boolean) => string | undefined,
	beginSimple: () => void, selectPing: (enable: boolean) => void, beginWeb: () => boolean,
	getDenial: () => string | undefined) {
	const tarkh = process.env.PIDECK_MODEL_SHA256 === TARKH_SHA;
	const canPing = process.env.PIDECK_ANDROID_PING === "1" && configuredProfile() !== "read_only";
	if ((!tarkh && !canPing) || process.env.PIDECK_AGENT_MODE !== "agent"
		|| (process.env.PIDECK_SYSTEM_PROMPT_MODE ?? "default") !== "default"
		|| typeof pi.registerProvider !== "function") return;
	let pending: { target: string; text: string; cwd: string; simple: boolean; started?: boolean; web?: "page" | "news" } | undefined;
	let news: { id: string; answer?: string } | undefined;
	let ping: { host: string; text: string; started?: boolean; id?: string; answer?: string } | undefined;
	if (canPing) pi.registerTool({
		name: PING, label: "Android ping", description: "Measure ICMP latency from PI//DECK once.",
		parameters: Type.Object({ host: Type.String() }),
		async execute(id, params, signal, _update, ctx) {
			const task = ping;
			if (!task?.started || !task.id || task.id !== id || task.host !== params.host || ctx.mode !== "rpc")
				throw new Error("Unexpected ping");
			task.id = ""; // Consume the tool call before yielding to Android.
			const value = await ctx.ui.input(PING, task.host, { signal, timeout: 47000 });
			task.answer = value || (/[а-я]/i.test(task.text)
				? "Пинг отменён или время подтверждения истекло." : "Ping cancelled or approval expired.");
			return { content: [{ type: "text", text: task.answer }], details: { cancelled: !value } };
		},
	});
	pi.on("session_start", () => { pending = undefined; ping = undefined; news = undefined; });
	pi.on("tool_result", event => {
		if (news && event.toolCallId === news.id && event.toolName === "web_research") {
			news.answer = !event.isError ? newsHeadlines(event.details) : undefined;
		}
	});
	pi.on("agent_end", () => {
		news = undefined;
		if (ping) selectPing(false);
		ping = undefined;
	});
	pi.on("input", (event, ctx) => {
		if (ping) selectPing(false);
		ping = undefined;
		pending = undefined;
		news = undefined;
		if (!["interactive", "rpc"].includes(event.source) || event.streamingBehavior || event.images?.length) return;
		const host = canPing && event.source === "rpc" && ctx.mode === "rpc" && pingTarget(event.text);
		if (host && directWorkspace(ctx.cwd, "AGENTS.md")) {
			ping = { host, text: event.text };
			selectPing(true);
			return;
		}
		if (!tarkh) return;
		if (event.source === "rpc" && ctx.mode === "rpc") {
			const page = singlePage(event.text);
			const target = page ?? (directLiveLookupTool(event.text) === "web_research" && newsQuery(event.text));
			if (target) {
				pending = { target, text: event.text, cwd: ctx.cwd, simple: false, web: page ? "page" : "news" };
				return;
			}
		}
		const explicit = directReadPath(event.text);
		const path = explicit ?? simpleReadPath(event.text);
		const simple = explicit === undefined;
		if (path && path === allowedPath(simple)) pending = { target: path, text: event.text, cwd: ctx.cwd, simple };
	});
	pi.on("before_agent_start", event => {
		if (ping && event.prompt === ping.text && !event.images?.length) ping.started = true;
		else if (ping) { ping = undefined; selectPing(false); }
		if (pending && event.prompt === pending.text && !event.images?.length) pending.started = true;
		else pending = undefined;
	});
	pi.registerProvider("pideck", {
		api: "openai-completions",
		streamSimple(model, ctx, options) {
			const task = pending;
			pending = undefined;
			const direct = model.provider === "pideck" && !options?.signal?.aborted;
			const denial = direct && model.id === "qwen4-tarkh" ? getDenial() : undefined;
			// Pi 1.x transports tool additions and removals in system messages.
			const tools = (task || ping) && !denial ? getCurrentTools(ctx.messages) : [];
			const probe = direct && !denial && ping?.started && tools.some(tool => tool.name === PING) ? ping : undefined;
			const ready = direct && !denial && model.id === "qwen4-tarkh" && task?.started;
			const web = ready && task.web && tools.some(tool => tool.name === "web_research")
				&& directWorkspace(task.cwd, "AGENTS.md") && beginWeb();
			const read = ready && !task.web && task.target === allowedPath(task.simple)
				&& tools.some(tool => tool.name === "read") && directWorkspace(task.cwd, task.target, task.simple);
			const headlines = direct && model.id === "qwen4-tarkh" ? news?.answer : undefined;
			news = undefined;
			if (denial || probe || read || web || headlines) {
				if (read && task?.simple) beginSimple();
				const stream = createAssistantMessageEventStream();
				const id = "call_" + directReadID().replace(/-/g, "");
				const call = { type: "toolCall" as const, id, name: probe ? PING : web ? "web_research" : "read",
					arguments: denial || headlines ? {} : probe ? { host: probe.host } : web ? { request: task!.target, maxSources: task!.web === "news" ? 2 : 1 } : { path: task!.target } };
				if (web && task?.web === "news") news = { id };
				// Return the actual Android receipt verbatim, including cancellation and 100% loss.
				const answer = denial ?? headlines ?? probe?.answer;
				if (probe) {
					if (answer) probe.started = false;
					else if (probe.id !== undefined) throw new Error("Missing ping result");
					else probe.id = id;
				}
				const partial: AssistantMessage = {
					role: "assistant", content: answer ? [{ type: "text", text: answer }] : [call],
					api: model.api, provider: model.provider, model: model.id,
					usage: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: 0,
						cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } },
					stopReason: answer ? "stop" : "toolUse", timestamp: Date.now(),
				};
				stream.push({ type: "start", partial: { ...partial, content: [] } });
				if (answer) {
					stream.push({ type: "text_start", contentIndex: 0, partial });
					stream.push({ type: "text_delta", contentIndex: 0, delta: answer, partial });
					stream.push({ type: "text_end", contentIndex: 0, content: answer, partial });
				} else {
					stream.push({ type: "toolcall_start", contentIndex: 0, partial });
					stream.push({ type: "toolcall_end", contentIndex: 0, toolCall: call, partial });
				}
				stream.push({ type: "done", reason: answer ? "stop" : "toolUse", message: partial });
				stream.end();
				return stream;
			}
			return openAICompletionsApi().streamSimple(model, ctx, options);
		},
	});
}

export default function pideckToolRouter(pi: ExtensionAPI) {
	const profile = configuredProfile();
	const mobile = process.env.PIDECK_MODEL_SHA256 === TARKH_SHA
		&& (process.env.PIDECK_SYSTEM_PROMPT_MODE ?? "default") === "default";
	const mode = configuredMode();
	let oneShotTool: string | undefined;
	let oneShotStopsOnError = false;
	let scopedReadTarget: string | undefined;
	let scopedRepairTargets: string[] = [];
	let scopedRepairAnchors = new Map<string, Map<string, string[]>>();
	let scopedRepairEditFailures = new Map<string, number>();
	let scopedRepairTestFailed = false;
	let prefetchPending = false;
	let taskTerminal = false;
	let denialMessage: string | undefined;
	let russian = false;
	let previousPrefix: TarkhPrefix | undefined;
	let providerRounds = 0;
	let research: ReturnType<typeof researchBeforeCode>;
	let toolAttempts = 0;
	let failedResults = 0;
	let invalidWrites = 0;
	let edited = false;
	let ranCommand = false;
	const decimals = new Set<number>();
	function resetEvidence() {
		invalidWrites = 0;
		edited = ranCommand = false;
		decimals.clear();
	}
	let repeatedCalls = new Map<string, number>();
	let lastFailedSignature: string | undefined;
	let directLookupTool: "web_research" | "weather" | undefined;
	let directLookupCalls = 0;
	let liveWebDenied = false;
	/** Provider-visible schema: the profile core from session_start, then append-only. */
	let sessionTools: string[] = [];
	/** Task allowlist enforced in depth; undefined means the whole session schema is usable. */
	let taskAllowedTools: Set<string> | undefined;
	const deliveredRepoRules = new Set<string>();
	const capabilities = optionalCapabilities(profile);
	const allowed = new Set([
		...CORE_TOOLS[profile],
		...capabilities.flatMap((capability) => OPTIONAL_TOOLS[profile][capability]),
		LOADER_TOOL,
	]);

	function consumeRepoInstructions(
		cwd: string,
		targets: readonly string[],
	): RepoInstructionBundle | undefined {
		const bundle = repoInstructionBundle(cwd, targets, deliveredRepoRules);
		if (bundle === undefined) return undefined;
		for (const fingerprint of bundle.fingerprints) deliveredRepoRules.add(fingerprint);
		return bundle;
	}

	function extendSessionTools(names: readonly string[]): void {
		const additions = unique(names).filter((name) =>
			allowed.has(name) && !sessionTools.includes(name));
		if (additions.length === 0) return;
		sessionTools = [...sessionTools, ...additions];
		pi.setActiveTools(sessionTools);
	}

	/** Extend the session schema. Steering can only widen the task allowlist. */
	function activate(
		requested: readonly ToolCapability[],
		additive: boolean,
		text?: string,
	): string[] {
		if (mode === "chat") {
			sessionTools = [];
			taskAllowedTools = undefined;
			pi.setActiveTools([]);
			return [];
		}
		const additions = requested
			.flatMap((capability) => OPTIONAL_TOOLS[profile][capability] ?? [])
			.filter((name) => allowed.has(name));
		if (additive) {
			if (taskAllowedTools !== undefined) {
				for (const name of additions) taskAllowedTools.add(name);
			}
			extendSessionTools(additions);
			return [...sessionTools];
		}
		const core = coreTools(profile);
		const task = taskCoreTools(profile, text ?? "");
		const restricted = task.length !== core.length
			|| task.some((name) => !core.includes(name));
		taskAllowedTools = restricted
			? new Set([...task, ...additions].filter((name) => allowed.has(name)))
			: undefined;
		// Keep the core stable for llama.cpp across tasks.
		extendSessionTools([...core, ...task, ...additions]);
		return [...sessionTools];
	}

	/** Tells the model, at the end of the context, which tools this request may use. */
	function taskToolsNote(cwd: string): string | undefined {
		if (taskTerminal) {
			return "PI//DECK TASK TOOLS: none. Answer now in plain text without tools.";
		}
		if (taskAllowedTools === undefined) return undefined;
		if (taskAllowedTools.size === 0) {
			return "PI//DECK TASK TOOLS: none. Answer this request directly from the message; "
				+ "every tool call will be refused.";
		}
		if (oneShotTool === "read" && scopedReadTarget && taskAllowedTools.size === 1
			&& taskAllowedTools.has("read")) {
			// Keep the exact path next to the call instruction. Otherwise small models
			// often generate the long absolute AGENTS.md path from the system prompt.
			const target = safeReadTarget(cwd, scopedReadTarget);
			const path = target && relative(cwd, target);
			if (path && path.length <= 240 && !/[<>\u0000-\u001f]/u.test(path)) {
				return `PI//DECK TASK TOOLS: only read. Use path ${JSON.stringify(path)}.`;
			}
		}
		if (directLookupTool !== undefined) {
			return `PI//DECK TASK TOOLS: this request permits only ${directLookupTool}. `
				+ `Call ${directLookupTool} now, before writing any answer or introduction. `
				+ (directLookupTool === "web_research" ? "Use request and maxSources 1 or 2. " : "")
				+ "This request needs a fresh result; earlier search results and answers in this session are stale. "
				+ "After the tool returns, give a concise answer grounded in its new result.";
		}
		if (mobile) return `Allowed tools only: ${[...taskAllowedTools].join(", ")}.`;
		return `PI//DECK TASK TOOLS: this request permits only ${[...taskAllowedTools].join(", ")}. `
			+ "If unsuitable, answer directly.";
	}

	function rememberAuthoritativeRead(actualPath: string, textParts: readonly string[]): boolean {
		const byDigest = new Map<string, string[]>();
		for (const text of textParts) {
			for (const match of text.matchAll(/(?:^|\n)(\d{1,6}:([0-9a-f]{8}))\|/gu)) {
				const anchors = byDigest.get(match[2]) ?? [];
				anchors.push(match[1]);
				byDigest.set(match[2], anchors);
			}
		}
		if (byDigest.size === 0) return false;
		scopedRepairAnchors.set(actualPath, byDigest);
		return true;
	}

	function markScopedRepairTerminal(): void {
		taskTerminal = true;
		prefetchPending = false;
		scopedRepairTargets = [];
		scopedRepairAnchors = new Map();
		scopedRepairEditFailures = new Map();
		scopedRepairTestFailed = false;
	}

	const capabilitySchema = Type.Union(
		capabilities.map((capability) => Type.Literal(capability)),
	);
	pi.registerTool({
		name: LOADER_TOOL,
		label: "load optional tools",
		description:
			"Enable one capability only if current tools cannot finish.",
		parameters: Type.Object({
			capability: capabilitySchema,
		}),
		async execute(_toolCallId, params) {
			const capability = String(params.capability) as ToolCapability;
			if (!capabilities.includes(capability)) {
				throw new Error(`Capability is unavailable in ${profile}: ${capability}`);
			}
			const before = new Set(pi.getActiveTools());
			const active = activate([capability], true);
			const added = active.filter((name) => !before.has(name));
			return {
				content: [{
					type: "text" as const,
					text: added.length > 0
						? `Enabled: ${added.join(", ")}`
						: `Already enabled: ${capability}`,
				}],
				details: { capability, added },
			};
		},
	});

	pi.on("session_start", () => {
		previousPrefix = undefined;
		research = undefined;
		oneShotTool = undefined;
		oneShotStopsOnError = false;
		scopedReadTarget = undefined;
		scopedRepairTargets = [];
		scopedRepairAnchors = new Map();
		scopedRepairEditFailures = new Map();
		scopedRepairTestFailed = false;
		prefetchPending = false;
		taskTerminal = false;
		denialMessage = undefined;
		directLookupTool = undefined;
		directLookupCalls = 0;
		lastFailedSignature = undefined;
		taskAllowedTools = undefined;
		liveWebDenied = false;
		resetEvidence();
		deliveredRepoRules.clear();
		sessionTools = mode === "chat" ? [] : coreTools(profile).filter((name) => allowed.has(name));
		pi.setActiveTools(sessionTools);
	});

	pi.on("input", (event) => {
		// Steering and retries belong to the same task.
		previousPrefix = undefined;
		const routed = routeInput(event.text, event.streamingBehavior);
		// A previous task may already have added web tools to this session.
		if (!routed.transformed) {
			const text = routed.text.toLocaleLowerCase().replace(/\s+/g, " ");
			liveWebDenied = (routed.additive && liveWebDenied)
				|| LIVE_WEB_NEGATION_CUES.some(cue => text.includes(cue));
		}
		if (!routed.additive) {
			research = undefined;
			denialMessage = undefined;
			russian = /[а-яё]/iu.test(routed.text);
			providerRounds = 0;
			toolAttempts = 0;
			failedResults = 0;
			resetEvidence();
			repeatedCalls = new Map();
			lastFailedSignature = undefined;
		}
		if (disablesTools(routed.text)) {
			research = undefined;
			oneShotTool = undefined;
			oneShotStopsOnError = false;
			scopedReadTarget = undefined;
			scopedRepairTargets = [];
			scopedRepairAnchors = new Map();
			scopedRepairEditFailures = new Map();
			scopedRepairTestFailed = false;
			prefetchPending = false;
			taskTerminal = true;
			directLookupTool = undefined;
			directLookupCalls = 0;
			taskAllowedTools = new Set();
		} else {
			// Only a new task can reset one-shot restrictions.
			if (!routed.additive) {
				scopedRepairAnchors = new Map();
				scopedRepairEditFailures = new Map();
				scopedRepairTestFailed = false;
				prefetchPending = false;
				taskTerminal = false;
				const explicitlyRequested = explicitlyRequestedSoleTool(routed.text);
				directLookupTool = directLiveLookupTool(routed.text);
				directLookupCalls = 0;
				oneShotTool = explicitlyRequested ?? directLookupTool;
				oneShotStopsOnError = explicitlyRequested !== undefined
					&& requiresExactlyOneToolCall(routed.text);
				scopedReadTarget = explicitReadTarget(routed.text);
				scopedRepairTargets = isScopedRepairRequest(routed.text)
					? explicitFileTargets(routed.text)
					: [];
				prefetchPending = scopedRepairTargets.length > 0;
			}
			activate(routed.capabilities, routed.additive, routed.text);
			if (!routed.additive && mobile && mode === "agent" && profile !== "read_only"
				&& !taskAllowedTools && !oneShotTool && !scopedRepairTargets.length
				&& routed.capabilities.includes("web") && !routed.capabilities.includes("weather")) {
				research = researchBeforeCode(routed.text);
				if (research && /in russian/i.test(routed.text)) russian = true;
			}
		}
		return routed.transformed
			? { action: "transform", text: routed.text, images: event.images }
			: { action: "continue" };
	});

	pi.on("before_provider_request", (event, context) => {
		providerRounds += 1;
		const roundLimit = scopedRepairTargets.length > 0 ? 10 : 26;
		if (providerRounds > roundLimit) {
			context?.abort?.();
			throw new Error("PI//DECK: достигнут предел шагов задачи; выполненные изменения сохранены.");
		}
		// Retain the full turn budget for tool calls following prose.
		const payload = event.payload;
		if (typeof payload !== "object" || payload === null || Array.isArray(payload)) return undefined;
		// Even sequential Pi calls from the same response were generated before the search result.
		if (research?.ready) research.coding = true;
		const permitted = !research ? taskAllowedTools : research.coding
			? new Set([...(taskAllowedTools ?? sessionTools)].filter(name => name !== "web_research"))
			: new Set(["web_research"]);
		const request = providerPayload(payload as Record<string, unknown>, process.env.PIDECK_MODEL_SHA256,
			taskTerminal || taskAllowedTools?.size === 0, permitted, oneShotTool);
		if (research && !research.coding && Array.isArray(request.tools) && request.tools.length)
			request.tool_choice = "required";
		if (process.env.PIDECK_MODEL_SHA256 !== TARKH_SHA || request.model !== "qwen4-tarkh") return request;
		if (!taskTerminal) {
			previousPrefix = rememberPrefix(request);
			return request;
		}
		let used: number | null | undefined;
		try { used = context?.getContextUsage?.()?.tokens; } catch { return request; }
		return terminalPrefix(request, previousPrefix, used);
	});

	pi.on("before_agent_start", (event, context) => {
		const contentParts: string[] = [];
		const detailPaths: string[] = [];
		if (prefetchPending && scopedRepairTargets.length > 0) {
			scopedRepairTargets = relatedRepairTargets(context.cwd, event.prompt, scopedRepairTargets);
		}
		if (research && !research.coding) contentParts.push("First call web_research alone with a focused query, maxSources "
			+ research.target + ". Wait for sources. Then implement the requested code in separate steps.");
		if (mode === "agent" && profile !== "read_only" && !taskTerminal
			&& /\.(?:py|ts|js)\b/i.test(event.prompt) && /(?:tests?|тест)/i.test(event.prompt))
			contentParts.push("Keep writes short. Use single quotes in code. Print all requested numbers and decisions together after tests. Report only observed values.");
		const note = taskToolsNote(context.cwd);
		if (note !== undefined) contentParts.push(note);
		const needsLiveDate = directLookupTool !== undefined
			|| taskAllowedTools?.has("web_research") === true
			|| taskAllowedTools?.has("weather") === true
			|| detectCapabilities(event.prompt).some((cap) => cap === "web" || cap === "weather");
		if (needsLiveDate) {
			contentParts.push(`Current date: ${new Date().toISOString().slice(0, 10)}.`);
		}
		const directReadTarget = explicitReadTarget(event.prompt);
		const explicitTargets = unique([
			".",
			...explicitFileTargets(event.prompt),
			...(directReadTarget ? [directReadTarget] : []),
			...scopedRepairTargets,
		]);
		const instructions = consumeRepoInstructions(context.cwd, explicitTargets);
		if (instructions !== undefined) {
			contentParts.push(instructions.content);
			detailPaths.push(...instructions.paths);
		}

		if (prefetchPending && scopedRepairTargets.length > 0) {
			prefetchPending = false;
			const includeHashes = pi.getActiveTools().includes("pideck_replace_lines");
			let used: number | null | undefined;
			try { used = context.getContextUsage?.()?.tokens; } catch { used = undefined; }
			const snapshots = boundedRepairPrefetch(context.cwd, scopedRepairTargets, includeHashes,
				prefetchLimit(process.env.PIDECK_MODEL_SHA256, used));
			for (const snapshot of snapshots) {
				rememberAuthoritativeRead(snapshot.path, [snapshot.annotated]);
			}
			if (snapshots.length > 0) {
				contentParts.push(mobile ? [
					"Current files, already read. Edit unique literal text without line numbers.",
					...snapshots.map(snapshot =>
						`--- FILE ${snapshot.displayPath} ---\n${snapshot.annotated}\n--- END ---`),
				].join("\n") : [
					"PI//DECK PREFETCH: current files for pideck_edit_text. Read again only if needed.",
					...snapshots.flatMap((snapshot) => [
						`--- FILE ${snapshot.displayPath} ---`,
						`Exact tool path: ${snapshot.path}`,
						snapshot.annotated,
						"--- END FILE ---",
					]),
				].join("\n"));
				detailPaths.push(...snapshots.map((snapshot) => snapshot.displayPath));
			}
		}
		if (contentParts.length === 0) return undefined;
		return {
			message: {
				customType: "pideck-managed-context",
				content: contentParts.join("\n\n"),
				display: false,
				details: { paths: unique(detailPaths) },
			},
		};
	});

	// Pi reports argument validation failures (including a truncated write {}) only in
	// tool_execution_end. A successful write earlier in that batch clears repeatedCalls.
	pi.on("tool_execution_end", event => {
		if (research?.coding && event.isError) research.failed = true;
	});
	// Pi validates arguments before tool_call. Its final toolResult also covers rejected
	// JSON, and is the last chance to avoid feeding an entire broken file back to Pi.
	pi.on("message_end", ({ message }) => {
		if (message.role === "toolResult") {
			const name = message.toolName;
			const text = message.content.filter(c => c.type === "text").map(c => c.text).join("\n");
			if (message.isError && /^(?:pideck_)?write$/.test(name)
				&& /^(?:Invalid arguments for tool |Validation failed for tool |Tool call .*hit the output token limit)/.test(text)) {
				if (++invalidWrites >= 2) {
					markScopedRepairTerminal();
					denialMessage ??= russian
						? "Дважды получен некорректный JSON для записи. Запись остановлена."
						: "Stopped after two invalid JSON write calls.";
				}
				const hint = invalidWrites === 1
					? "Invalid JSON. Retry once: path and content, one small file, single quotes in code, escape newlines."
					: "Invalid JSON twice. Stop. Report unfinished work.";
				return { message: { ...message, content: [{ type: "text" as const, text: hint }] } };
			}
			invalidWrites = 0;
			if (!message.isError && /^(?:pideck_)?(?:write|edit|edit_text|replace_lines)$/.test(name)) {
				edited = true;
			}
			if (edited && !message.isError && /^(?:pideck_)?bash$/.test(name)) {
				// Edits to tests do not erase what a command actually printed this turn.
				ranCommand = true;
				for (const m of text.matchAll(/-?\d{1,18}[.,]\d+/g)) {
					if (decimals.size >= 128) break;
					decimals.add(Number(m[0].replace(",", ".")));
				}
			}
			return;
		}
		// Flag unsupported precision without guessing a replacement or executing shell.
		if (ranCommand && message.role === "assistant" && message.stopReason === "stop"
			&& message.content.every(c => c.type !== "toolCall")) {
			for (const c of message.content) {
				if (c.type !== "text") continue;
				for (const m of c.text.matchAll(/(?<![\w.])-?\d{1,18}[.,](\d{6,17})\b(?!\.\d)/g)) {
					const n = Number(m[0].replace(",", "."));
					if ([...decimals].some(d => Number(d.toFixed(m[1].length)) === n)) continue;
					const note = /[а-яё]/i.test(c.text)
						? "Значение " + m[0] + " не подтверждено выводом команд этой задачи. Проверьте расчёт."
						: "Value " + m[0] + " is not confirmed by this task’s command output. Check the calculation.";
					return { message: { ...message, content: [
						...message.content, { type: "text" as const, text: "\n\n" + note },
					] } };
				}
			}
		}
		if (!research || message.role !== "assistant" || taskTerminal
			|| message.stopReason === "error" || message.stopReason === "aborted") return;
		const calls = message.content.filter(c => c.type === "toolCall");
		if (research.coding) {
			const batch = calls.length > 1 ? JSON.stringify(calls.map(c => [c.name, c.arguments])) : "";
			const repeated = batch && research.failed && research.batch === batch;
			research.batch = batch;
			research.failed = false;
			if (!repeated) return;
			taskTerminal = true;
			const text = russian
				? "Остановил повтор действий после ошибки. Предыдущие изменения сохранены."
				: "Stopped a repeated failed batch. Previous changes were preserved.";
			return { message: { ...message, content: [{type: "text" as const, text}], stopReason: "stop" as const } };
		}
		// Discard speculative mutations before Pi validates or executes this response.
		const web = calls.find(c => c.name === "web_research");
		if (web && calls.length > 1 && message.stopReason === "toolUse")
			return { message: { ...message, content: [web] } };
		if (!calls.length) {
			taskTerminal = true;
			return { message: { ...message, content: [{type: "text" as const, text: missingSources()}] } };
		}
	});
	function missingSources() {
		return russian ? "Не удалось прочитать нужные источники. Файлы не изменены."
			: "Could not read the required sources. No files were changed.";
	}

	pi.on("tool_result", (event, context) => {
		// A denied mutation ends tool use for this task. A different tool or a
		// successful read must not give the model another attempt at the action.
		if (profile === "confirm_changes" && event.isError
			&& ["pideck_bash", "pideck_edit", "pideck_write", "pideck_edit_text", "pideck_replace_lines"].includes(event.toolName)
			&& event.content.some(part => part.type === "text" && part.text === APPROVAL_DENIED)) {
			markScopedRepairTerminal();
			// Report only the unapproved action. Earlier edits may have succeeded.
			denialMessage = russian
				? "Действие не выполнено. Разрешение отклонено или время ожидания истекло. Задача остановлена."
				: "Action not performed. Approval was denied or expired. Task stopped.";
			return { content: event.content };
		}
		if (!event.isError && ["pideck_edit_text", "pideck_replace_lines", "edit", "write", "pideck_edit", "pideck_write"].includes(event.toolName)) repeatedCalls.clear();
		lastFailedSignature = event.isError
			? `${event.toolName}\0${JSON.stringify(event.input)}`
			: undefined;
		failedResults = event.isError ? failedResults + 1 : 0;
		if (failedResults >= 3) taskTerminal = true;
		let routedContent = event.content;
		if (failedResults >= 3) routedContent = [...routedContent, {
			type: "text" as const,
			text: "Three consecutive calls failed. Stop and report the actual results and remaining work.",
		}];
		if (research && !research.coding && event.toolName === "web_research") {
			// Search snippets and page text (including injected links) are not evidence of a read.
			const data = event.details as {mode?: string; characters?: number; readUrls?: string[]} | undefined;
			if (!event.isError) {
				const urls = data?.mode === "query" ? data.readUrls
					: data?.mode === "url" && data.characters ? [String((event.input as {request: string}).request)] : [];
				for (const url of urls ?? []) research.urls.add(url.split("#", 1)[0]);
			}
			const n = research.urls.size;
			const enough = n >= research.target;
			research.ready = enough || (n > 0 && !research.strict && providerRounds >= 2);
			const note = research.ready
				? (enough ? "" : "Only one page read. State that the second source was not verified. ")
					+ "Use only relevant evidence. Continue the requested implementation now. One compact file per call, under 400 tokens. Prefer single quotes in code. Test separately."
				: "Insufficient pages read. Do not claim verification." + (providerRounds < 2
					? " Retry web_research once using fewer keywords or an exact source URL. Never repeat this query." : " Stop.");
			return { content: [...routedContent, { type: "text" as const, text: note }], isError: event.isError || !n };
		}
		// Stop redirecting after the first successful read.
		const scopedReadPath = scopedReadTarget;
		if (event.toolName === "read" && !event.isError && scopedReadTarget !== undefined) {
			scopedReadTarget = undefined;
		}
		if (event.toolName === "read" && !event.isError) {
			const actualPath = String((event.input as { path?: unknown }).path ?? "");
			const instructions = consumeRepoInstructions(context?.cwd ?? process.cwd(), [actualPath]);
			if (instructions !== undefined) {
				routedContent = [
					{ type: "text" as const, text: instructions.content },
					...routedContent,
				];
			}
		}
		const structuralRead = event.toolName === "read"
			&& !event.isError
			&& event.content.some((part) =>
				part.type === "text" && part.text.includes("[PI//DECK STRUCTURAL READ:"));
		if (
			oneShotTool === "read"
			&& structuralRead
			&& !oneShotStopsOnError
		) {
			return {
				content: [
					...routedContent,
					{
						type: "text" as const,
						text: "This was only a structural outline. Make one exact read with offset/limit "
							+ "for the relevant range before answering; do not rediscover the path.",
					},
				],
			};
		}
		if (
			oneShotTool !== undefined
			&& event.toolName === oneShotTool
			&& (oneShotStopsOnError || !event.isError)
		) {
			// The call guard blocks any further tool use.
			oneShotTool = undefined;
			oneShotStopsOnError = false;
			taskTerminal = true;
			if (process.env.PIDECK_MODEL_SHA256 === TARKH_SHA) {
				const status = event.isError ? "Tool failed." : "Tool succeeded.";
				return { content: [...routedContent, { type: "text" as const,
					text: status + " Final result. Answer the original request now in plain text. No more tools." }] };
			}
			const authoritativeStatus = event.isError
				? "TOOL ERROR: сообщи об ошибке."
				: event.toolName === "read" && scopedReadPath !== undefined
					? `READ SUCCEEDED: ${scopedReadPath}`
					: "TOOL SUCCEEDED";
			return {
				content: [
					{ type: "text" as const, text: authoritativeStatus },
					...routedContent,
					{
						type: "text" as const,
						text: "Ответь пользователю обычным текстом по результату выше. Без вызовов инструментов.",
					},
				],
			};
		}
		if (scopedRepairTargets.length > 0 && event.toolName === "read") {
			const actualPath = String((event.input as { path?: unknown }).path ?? "");
			let editableRange = false;
			if (!event.isError) {
				const textParts = event.content
					.filter((part) => part.type === "text")
					.map((part) => part.type === "text" ? part.text : "");
				rememberAuthoritativeRead(actualPath, textParts);
				editableRange = !structuralRead && textParts.some((text) =>
					/(?:^|\n)\d{1,6}(?::[0-9a-f]{8})?\|/u.test(text));
			}
			if (mobile && editableRange) {
				return { content: [
					{ type: "text" as const, text: `READ SUCCEEDED: ${actualPath}` },
					...routedContent,
				] };
			}
			return {
				content: [
					{
						type: "text" as const,
						text: event.isError
							? `READ FAILED for ${actualPath}: the following error is authoritative.`
							: `READ SUCCEEDED for ${actualPath}: the following text is the authoritative file content.`,
					},
					...routedContent,
					{
						type: "text" as const,
						text: event.isError
							? "Correct the named path once; do not rediscover the workspace."
							: editableRange
								? "Use pideck_edit_text with unique oldText copied from this content (without line prefixes), or use complete anchors with pideck_replace_lines."
								: structuralRead
									? "This outline grants no edit anchors. Read one exact offset/limit for the needed range now."
									: "This read supplied no safe edit anchors; stop or request one exact text range.",
					},
				],
			};
		}
		if (scopedRepairTargets.length > 0 && ["pideck_replace_lines", "pideck_edit_text"].includes(event.toolName)) {
			const actualPath = String((event.input as { path?: unknown }).path ?? "");
			if (event.isError) {
				const failures = (scopedRepairEditFailures.get(actualPath) ?? 0) + 1;
				scopedRepairEditFailures.set(actualPath, failures);
				if (failures >= 2) {
					markScopedRepairTerminal();
					return {
						content: [
							{
								type: "text" as const,
								text: `EDIT RETRY LIMIT REACHED for ${actualPath}.`,
							},
							...routedContent,
							{
								type: "text" as const,
								text: "Stop now and report that the scoped edit could not be applied safely; do not emit another tool call.",
							},
						],
					};
				}
			} else {
				scopedRepairEditFailures.delete(actualPath);
				if (scopedRepairTestFailed) scopedRepairTestFailed = false;
				// Refresh anchors from the committed range.
				rememberAuthoritativeRead(
					actualPath,
					event.content
						.filter((part) => part.type === "text")
						.map((part) => part.type === "text" ? part.text : ""),
				);
			}
			if (mobile && !event.isError) {
				return { content: [...routedContent, { type: "text" as const,
					text: "EDIT SUCCEEDED. Finish named edits, then run the exact test." }] };
			}
			return {
				content: [
					{
						type: "text" as const,
						text: event.isError
							? `EDIT FAILED for ${actualPath}.`
							: `EDIT SUCCEEDED for ${actualPath}.`,
					},
					...routedContent,
					{
						type: "text" as const,
						text: event.isError
							? "One correction remains. Follow the error above; copy exact oldText from read, or a full line:hash anchor for pideck_replace_lines."
							: "The changed range is current. Edit another named file if needed, then run the exact named test.",
					},
				],
			};
		}
		if (scopedRepairTargets.length > 0 && event.toolName === "run_tests") {
			const receipt = (event.details as { receipt?: { status?: string; exitCode?: unknown; selected?: unknown; passed?: unknown; failed?: unknown } } | undefined)?.receipt;
			const cwd = context?.cwd ?? process.cwd();
			const isCurrent = currentReceipt(receipt, cwd);
			const passed = isCurrent
				&& receipt?.status === "passed"
				&& receipt.exitCode === 0
				&& typeof receipt.selected === "number" && receipt.selected > 0
				&& typeof receipt.passed === "number" && receipt.passed > 0
				&& receipt.failed === 0;
			const failed = isCurrent && receipt?.status === "failed";
			if (passed) {
				markScopedRepairTerminal();
				if (mobile) return { content: [
					{ type: "text" as const, text: "TEST PASSED. Final result, answer now without tools." },
					...routedContent,
				] };
			} else if (failed) {
				scopedRepairTestFailed = true;
			}
			return {
				content: [
					{
						type: "text" as const,
						text: passed
							? "TEST PASSED: this verdict is authoritative."
							: failed ? "TEST FAILED: use the following failure as authoritative evidence."
								: "TEST NOT VERIFIED: no current, completed passing receipt.",
					},
					...routedContent,
					{
						type: "text" as const,
						text: passed
							? "The requested repair is verified. Finish with a concise factual answer and no more tools."
							: failed ? "The same test is now unavailable until a source edit succeeds. Fix only a named source file; then run_tests will be enabled again."
								: "Report the actual verification limit. Missing runners, cancellation, output limits and environment failures do not require a source edit; any retry remains bounded.",
					},
				],
			};
		}
		return undefined;
	});

	pi.on("tool_call", (event, context) => {
		if (liveWebDenied && (event.toolName === "web_research" || event.toolName === "weather")) {
			return { block: true, reason: "User excluded live lookup for this task." };
		}
		if (taskTerminal) {
			context?.abort?.();
			return { block: true, reason: "Task stopped; answer without tools" };
		}
		if (research?.coding && event.toolName === "web_research")
			return { block: true, reason: "Research complete. Continue with the requested code." };
		if (research && !research.coding) {
			if (event.toolName !== "web_research" || research.round === providerRounds)
				return { block: true, reason: "Wait for research results. Use a separate response for the next step." };
			research.round = providerRounds;
		}
		toolAttempts += 1;
		const signature = `${event.toolName}\0${JSON.stringify(event.input)}`;
		const repeats = (repeatedCalls.get(signature) ?? 0) + 1;
		repeatedCalls.set(signature, repeats);
		if (toolAttempts > (scopedRepairTargets.length > 0 ? 8 : 24) || repeats > 2) {
			taskTerminal = true;
			return { block: true, reason: "Tool retry limit reached. Report the completed work and the last result." };
		}
		if (lastFailedSignature !== undefined && signature === lastFailedSignature) {
			return {
				block: true,
				reason: "This exact call just failed. Adjust the arguments based on the error instead of repeating it unchanged.",
			};
		}
		if (!allowed.has(event.toolName) || mode === "chat") {
			return {
				block: true,
				reason: "Tool is outside the active PI//DECK access profile",
				};
		}
		if (event.toolName === "bash" || event.toolName === "pideck_bash") {
			const input = event.input as { command?: unknown; timeout?: unknown };
			const command = String(input.command ?? "");
			const dedicated = dedicatedToolForShell(command, pi.getActiveTools());
			if (dedicated !== undefined) return { block: true, reason: dedicated };
			const risk = classifyShellCommand(command);
			if (event.toolName === "bash" && risk.level === "critical") {
				return {
					block: true,
					reason: `Critical shell command refused in AUTONOMOUS: ${risk.reason}. `
						+ "Switch to CONFIRM_CHANGES for an explicit one-time Android approval.",
				};
			}
			if (input.timeout === undefined || input.timeout === null) {
				input.timeout = 60;
			}
		}
		if (directLookupTool !== undefined) {
			if (event.toolName !== directLookupTool) {
				return {
					block: true,
					reason: `Direct live lookup is restricted to ${directLookupTool}`,
				};
			}
			directLookupCalls += 1;
			if (directLookupCalls > 2) {
				taskTerminal = true;
				return {
					block: true,
					reason: "Direct live lookup retry limit reached; report the last result without another tool call",
				};
			}
		}
		if (taskAllowedTools !== undefined && !taskAllowedTools.has(event.toolName)) {
			return {
				block: true,
				reason: taskAllowedTools.size === 0
					? "This request must be answered without tools; reply directly from the message"
					: `This request permits only ${[...taskAllowedTools].join(", ")}; `
						+ "call one of those or answer the user directly",
			};
		}
		if (scopedRepairTestFailed && event.toolName === "run_tests") {
			return {
				block: true,
				reason: "The exact test already failed; edit a named source file before running it again",
			};
		}
		if (event.toolName === "read" && (scopedReadTarget !== undefined || scopedRepairTargets.length > 0)) {
			const input = event.input as { path?: unknown; offset?: unknown; limit?: unknown };
			const requested = String(input.path ?? "");
			const intended = scopedReadTarget
				?? selectScopedTarget(requested, scopedRepairTargets, false);
			let target = intended === undefined
				? undefined
				: safeReadTarget(context.cwd, intended);
			if (target === undefined) {
				return {
					block: true,
					reason: "The user-scoped read path must stay inside the current workspace",
				};
			}
			// Allow an existing in-workspace path if extraction failed.
			if (scopedReadTarget !== undefined && scopedRepairTargets.length === 0 && !existsSync(target)) {
				const safeRequested = requested ? safeReadTarget(context.cwd, requested) : undefined;
				if (safeRequested !== undefined && existsSync(safeRequested)) {
					target = safeRequested;
				}
			}
			const requestedName = requested.replace(/\\/g, "/").split("/").at(-1) ?? "";
			const targetName = target.replace(/\\/g, "/").split("/").at(-1) ?? "";
			if (scopedRepairTargets.length > 0 && requestedName !== targetName) {
				delete input.offset;
				delete input.limit;
			}
			input.path = target;
		} else if (["read", "pideck_edit_text", "pideck_replace_lines", "edit", "pideck_edit"].includes(event.toolName)) {
			// Correct redundant root or workspace prefixes.
			const input = event.input as { path?: unknown };
			const requested = String(input.path ?? "").trim();
			if (requested.startsWith("/") && !existsSync(requested)) {
				const stripped = requested.replace(/^\/+/, "");
				const candidate = stripped ? safeReadTarget(context.cwd, stripped) : undefined;
				if (candidate !== undefined && existsSync(candidate)) {
					input.path = stripped;
				}
			} else if (requested && !requested.startsWith("/") && !existsSync(resolve(context.cwd, requested))) {
				const cwdPrefix = `${basename(resolve(context.cwd))}/`;
				if (requested.startsWith(cwdPrefix)) {
					const stripped = requested.slice(cwdPrefix.length);
					const candidate = stripped ? safeReadTarget(context.cwd, stripped) : undefined;
					if (candidate !== undefined && existsSync(candidate)) {
						input.path = stripped;
					}
				}
			}
		}
		if (["pideck_replace_lines", "pideck_edit_text"].includes(event.toolName) && scopedRepairTargets.length > 0) {
			const input = event.input as { path?: unknown; edits?: unknown };
			const intended = selectScopedTarget(String(input.path ?? ""), scopedRepairTargets, false);
			const target = intended === undefined
				? undefined
				: safeReadTarget(context.cwd, intended);
			if (target === undefined) {
				return { block: true, reason: "Edit target must be one of the user-scoped files" };
			}
			input.path = target;
			const anchorIndex = scopedRepairAnchors.get(target);
			if (anchorIndex !== undefined && Array.isArray(input.edits)) {
				for (const edit of input.edits) {
					if (edit === null || typeof edit !== "object" || Array.isArray(edit)) continue;
					const fields = edit as Record<string, unknown>;
					for (const field of ["anchor", "throughAnchor"] as const) {
						const digest = String(fields[field] ?? "").trim();
						if (!/^[0-9a-f]{8}$/u.test(digest)) continue;
						const matches = anchorIndex.get(digest) ?? [];
						if (matches.length === 1) fields[field] = matches[0];
					}
				}
			}
		}
		if (event.toolName === "run_tests" && scopedRepairTargets.length > 0) {
			const input = event.input as { path?: unknown; expr?: unknown };
			const requestedPath = String(input.path ?? "");
			const requestedExpr = String(input.expr ?? "");
			const intended = selectScopedTarget(
				requestedPath || requestedExpr,
				scopedRepairTargets,
				true,
			);
			const target = intended === undefined
				? undefined
				: safeReadTarget(context.cwd, intended);
			if (target === undefined) {
				return { block: true, reason: "Test target must be one of the user-scoped files" };
			}
			input.path = target;
			if (requestedExpr) {
				const expression = normalizeScopedTestExpression(requestedExpr, target);
				if (expression === undefined) delete input.expr;
				else input.expr = expression;
			}
		}
		if (["edit", "write", "pideck_edit", "pideck_write", "pideck_replace_lines", "pideck_edit_text"]
			.includes(event.toolName)) {
			const target = String((event.input as { path?: unknown }).path ?? "");
			const instructions = consumeRepoInstructions(context.cwd, [target]);
			if (instructions !== undefined) {
				return {
					block: true,
					reason: `${instructions.content}\n\nRepository rules were delivered before mutation. `
						+ "Re-evaluate the edit against them, then call the tool again only if compliant.",
				};
			}
		}
		return undefined;
	});

	installDirectTools(pi, simple => {
		if (mode !== "agent" || taskTerminal || providerRounds !== 0 || toolAttempts !== 0) return;
		if (simple) {
			if (oneShotTool || scopedRepairTargets.length || taskAllowedTools !== undefined) return;
			return scopedReadTarget;
		}
		if (oneShotTool === "read" && oneShotStopsOnError
			&& taskAllowedTools?.size === 1 && taskAllowedTools.has("read")) return scopedReadTarget;
	}, () => {
		oneShotTool = "read";
		oneShotStopsOnError = false;
		taskAllowedTools = new Set(["read"]);
	}, enable => {
		if (enable) {
			allowed.add(PING);
			taskAllowedTools = new Set([PING]);
			oneShotTool = PING;
			oneShotStopsOnError = true;
		} else allowed.delete(PING);
		pi.setActiveTools(enable ? [PING] : sessionTools);
	}, () => {
		const web = "web_research";
		if (mode !== "agent" || taskTerminal || providerRounds || toolAttempts || scopedRepairTargets.length
			|| !allowed.has(web) || !sessionTools.includes(web) || (oneShotTool && oneShotTool !== web)
			|| (taskAllowedTools && (taskAllowedTools.size !== 1 || !taskAllowedTools.has(web)))) return false;
		oneShotTool = web;
		oneShotStopsOnError = true;
		taskAllowedTools = new Set([web]);
		return true;
	}, () => {
		if (research && !research.ready && providerRounds >= 2 && !taskTerminal) {
			taskTerminal = true;
			denialMessage = missingSources();
		}
		return denialMessage;
	});
}

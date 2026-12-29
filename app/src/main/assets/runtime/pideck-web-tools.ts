/**
 * Small, managed network tools for the phone-sized Pi runtime.
 *
 * PI//DECK deliberately starts Pi with --no-extensions, so this file is loaded explicitly from
 * the APK instead of trusting arbitrary packages from the user's Pi configuration. Requests are
 * bounded, abort-aware, and limited to fixed search/weather endpoints.
 */
import { Type } from "typebox";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

const USER_AGENT = "PI-DECK/0.3 (+https://github.com/)";
const REQUEST_TIMEOUT_MS = 20_000;
const EXA_REQUEST_ID = 1;
const SEARCH_PAUSE_MS = 60_000;
type SearchProvider = "Exa" | "DuckDuckGo";
// Only the next permitted timestamps are retained. No failed query or response is saved.
const pausedUntil: Record<SearchProvider, number> = { Exa: 0, DuckDuckGo: 0 };
const MAX_RESPONSE_BYTES = 256 * 1024;
const MAX_QUERY_CHARS = 500;
const MAX_RESULTS = 5;
const MAX_SNIPPET_CHARS = 520;
const MAX_PAGE_CHARS = 8_000;
const MAX_RESEARCH_PAGE_CHARS = 2_800;
const RESEARCH_CACHE_TTL_MS = 10 * 60 * 1_000;
const PAGE_CACHE_TTL_MS = 60_000;
const MAX_PAGE_CACHE_ENTRIES = 16;
const WEATHER_CACHE_TTL_MS = 5 * 60 * 1_000;
const MAX_RESEARCH_CACHE_ENTRIES = 32;
/**
 * Low on purpose. The fallback tells a third party which URL is being read, so it must fire
 * only when the direct read genuinely produced nothing usable — a JavaScript-only shell — and
 * not merely because a page is short. A short page is still a page.
 */
const MIN_DIRECT_PAGE_CHARS = 64;
const MAX_URL_CHARS = 2_000;

type SearchResult = {
	title: string;
	url: string;
	snippet: string;
};

type PageResult = {
	provider: string;
	title: string;
	text: string;
	truncated: boolean;
};

type ResearchResult = {
	text: string;
	details: Record<string, unknown>;
};

const researchCache = new Map<string, { expiresAt: number; result: ResearchResult }>();
const pageCache = new Map<string, { expiresAt: number; page: PageResult }>();

function requestSignal(signal?: AbortSignal): AbortSignal {
	const timeout = AbortSignal.timeout(REQUEST_TIMEOUT_MS);
	return signal ? AbortSignal.any([signal, timeout]) : timeout;
}

// Exa can leave the MCP stream open after its answer. Only dispatch a complete
// SSE event for this request. Never treat a partial JSON line as a result.
function exaEventReader() {
	const decoder = new TextDecoder();
	let pending = "";
	let data: string[] = [];
	return (chunk: Uint8Array): string | undefined => {
		const lines = decoder.decode(chunk, { stream: true }).split("\n");
		for (let i = 0; i + 1 < lines.length; i++) {
			const line = (pending + lines[i]).replace(/\r$/, "");
			pending = "";
			if (line.startsWith("data:")) data.push(line.slice(5).replace(/^ /, ""));
			if (line !== "" || !data.length) continue;
			const value = data.join("\n");
			data = [];
			let message;
			try { message = JSON.parse(value); } catch { continue; }
			if (message?.jsonrpc !== "2.0" || message.id !== EXA_REQUEST_ID) continue;
			if (message.error || message.result?.isError === true) return "data: " + JSON.stringify(message);
			if (!Array.isArray(message.result?.content)) continue;
			// Keep the normal Exa parser as the single source of snippet and URL rules.
			if (message.result.content.some((item: { type?: string; text?: string }) =>
				item?.type === "text" && typeof item.text === "string" && item.text.trim())) {
				return "data: " + JSON.stringify(message);
			}
		}
		pending += lines[lines.length - 1];
	};
}

async function boundedResponseText(response: Response, provider?: SearchProvider): Promise<string> {
	const declared = Number(response.headers.get("content-length"));
	if (Number.isFinite(declared) && declared > MAX_RESPONSE_BYTES) {
		void response.body?.cancel().catch(() => {});
		throw new Error("Network response exceeds the PI//DECK size limit");
	}
	if (!response.body) return "";

	const reader = response.body.getReader();
	const event = provider === "Exa" && /^text\/event-stream(?:\s*;|$)/i.test(response.headers.get("content-type") || "")
		? exaEventReader() : undefined;
	const chunks: Uint8Array[] = [];
	let total = 0;
	while (true) {
		const { done, value } = await reader.read();
		if (done) break;
		if (!value) continue;
		total += value.byteLength;
		if (total > MAX_RESPONSE_BYTES) {
			await reader.cancel();
			throw new Error("Network response exceeds the PI//DECK size limit");
		}
		const answer = event?.(value);
		if (answer !== undefined) {
			void reader.cancel().catch(() => {});
			return answer;
		}
		chunks.push(value);
	}

	const merged = new Uint8Array(total);
	let offset = 0;
	for (const chunk of chunks) {
		merged.set(chunk, offset);
		offset += chunk.byteLength;
	}
	return new TextDecoder().decode(merged);
}

function pauseSearch(provider: SearchProvider, response: Response): Error {
	const now = Date.now();
	const value = response.headers.get("Retry-After")?.trim() ?? "";
	const until = /^\d+$/.test(value) ? now + Number(value) * 1_000
		: /^[a-z]{3,},? /i.test(value) ? Date.parse(value) : NaN;
	// Parallel lookups may receive different instructions. Keep the longer wait.
	pausedUntil[provider] = Math.max(pausedUntil[provider],
		Number.isSafeInteger(until) && until > now ? until : now + SEARCH_PAUSE_MS);
	return new Error(`${provider} temporarily unavailable (HTTP ${response.status})`);
}

async function fetchText(
	url: string,
	init: RequestInit,
	signal: AbortSignal,
	provider?: SearchProvider,
): Promise<string> {
	signal.throwIfAborted();
	if (provider && Date.now() < pausedUntil[provider]) {
		throw new Error(`${provider} temporarily unavailable, retry later`);
	}
	const response = await fetch(url, {
		...init,
		headers: {
			"User-Agent": USER_AGENT,
			...init.headers,
		},
		signal,
	});
	signal.throwIfAborted();
	if (provider === "Exa" && (response.status === 403 || response.status === 429)) {
		void response.body?.cancel().catch(() => {});
		throw pauseSearch(provider, response);
	}
	if (!response.ok) {
		void response.body?.cancel().catch(() => {});
		throw new Error(`Network request failed with HTTP ${response.status}`);
	}
	const body = await boundedResponseText(response, provider);
	signal.throwIfAborted();
	if (provider === "DuckDuckGo" && response.status === 202
		&& (/<form\b[^>]*\sid\s*=\s*["']challenge-form["']/i.test(body)
			|| /<div\b[^>]*\sclass\s*=\s*["']anomaly-modal(?:__[-\w]+)?[\s"']/i.test(body))) {
		throw pauseSearch(provider, response);
	}
	return body;
}

function compact(value: string, maximum = MAX_SNIPPET_CHARS): string {
	const normalized = value.replace(/\s+/g, " ").trim();
	return normalized.length <= maximum
		? normalized
		: `${normalized.slice(0, maximum - 1).trimEnd()}…`;
}

function isPrivateOrLocalHost(hostname: string): boolean {
	const host = hostname.toLowerCase().replace(/^\[|\]$/g, "");
	if (!host || host === "localhost" || host.endsWith(".localhost")
		|| host.endsWith(".local") || host.endsWith(".internal")) {
		return true;
	}
	if (host === "::" || host === "::1" || host.startsWith("fe80:")
		|| host.startsWith("fc") || host.startsWith("fd") || host.startsWith("::ffff:")) {
		return true;
	}
	const ipv4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
	if (ipv4) {
		const [a, b] = [Number(ipv4[1]), Number(ipv4[2])];
		if (a === 0 || a === 10 || a === 127) return true;
		if (a === 169 && b === 254) return true;
		if (a === 192 && b === 168) return true;
		if (a === 172 && b >= 16 && b <= 31) return true;
		if (a === 100 && b >= 64 && b <= 127) return true;
	}
	return false;
}

export function safeHttpUrl(value: string): string | undefined {
	try {
		const url = new URL(value);
		if (url.protocol !== "http:" && url.protocol !== "https:") return undefined;
		if (isPrivateOrLocalHost(url.hostname)) return undefined;
		return url.toString();
	} catch {
		return undefined;
	}
}

function exaPayload(body: string): string {
	for (const line of body.split("\n")) {
		if (!line.startsWith("data:")) continue;
		const raw = line.slice(5).trim();
		if (!raw) continue;
		try {
			const parsed = JSON.parse(raw) as {
				id?: unknown;
				result?: {
					content?: Array<{ type?: string; text?: string }>;
					isError?: boolean;
				};
				error?: { message?: string };
			};
			// Do not resurrect a foreign event when the server closes the stream.
			if (parsed.id !== undefined && parsed.id !== EXA_REQUEST_ID) continue;
			if (parsed.error) throw new Error(parsed.error.message || "Search provider error");
			if (parsed.result?.isError) {
				throw new Error(
					parsed.result.content?.find((part) => part.type === "text")?.text
						|| "Search provider error",
				);
			}
			const text = parsed.result?.content?.find(
				(part) => part.type === "text" && typeof part.text === "string",
			)?.text;
			if (text) return text;
		} catch (error) {
			if (error instanceof SyntaxError) continue;
			throw error;
		}
	}

	try {
		const parsed = JSON.parse(body) as {
			result?: { content?: Array<{ type?: string; text?: string }> };
			error?: { message?: string };
		};
		if (parsed.error) throw new Error(parsed.error.message || "Search provider error");
		const text = parsed.result?.content?.find(
			(part) => part.type === "text" && typeof part.text === "string",
		)?.text;
		if (text) return text;
	} catch (error) {
		if (!(error instanceof SyntaxError)) throw error;
	}
	throw new Error("Search provider returned no readable content");
}

function parseExaResults(value: string): SearchResult[] {
	return value
		.split(/(?=^Title: )/m)
		.map((block) => {
			const title = compact(block.match(/^Title:\s*(.+)$/m)?.[1] || "", 220);
			const url = safeHttpUrl(block.match(/^URL:\s*(.+)$/m)?.[1]?.trim() || "");
			const contentStart = block.search(/\n(?:Text|Highlights):\s*\n/);
			const snippet = contentStart >= 0
				? compact(block.slice(contentStart).replace(/^\n(?:Text|Highlights):\s*\n/, ""))
				: "";
			return url && title ? { title, url, snippet } : undefined;
		})
		.filter((result): result is SearchResult => result !== undefined)
		.slice(0, MAX_RESULTS);
}

async function searchExa(query: string, signal: AbortSignal): Promise<SearchResult[]> {
	const body = await fetchText(
		"https://mcp.exa.ai/mcp",
		{
			method: "POST",
			headers: {
				"Content-Type": "application/json",
				"Accept": "application/json, text/event-stream",
			},
			body: JSON.stringify({
				jsonrpc: "2.0",
				id: EXA_REQUEST_ID,
				method: "tools/call",
				params: {
					name: "web_search_exa",
					arguments: {
						query,
						numResults: MAX_RESULTS,
						livecrawl: "fallback",
						type: "auto",
						contextMaxCharacters: 6_000,
					},
				},
			}),
		},
		signal,
		"Exa",
	);
	return parseExaResults(exaPayload(body));
}

function safeCodePoint(code: number, fallback: string): string {
	return Number.isInteger(code) && code >= 0 && code <= 0x10ffff
		? String.fromCodePoint(code)
		: fallback;
}

export function decodeHtml(value: string): string {
	const named: Record<string, string> = {
		amp: "&",
		apos: "'",
		gt: ">",
		hellip: "…",
		lt: "<",
		nbsp: " ",
		quot: "\"",
	};
	return value
		.replace(/<[^>]+>/g, " ")
		.replace(/&#(\d+);/g, (match, decimal: string) =>
			safeCodePoint(Number(decimal), match))
		.replace(/&#x([0-9a-f]+);/gi, (match, hexadecimal: string) =>
			safeCodePoint(Number.parseInt(hexadecimal, 16), match))
		.replace(/&([a-z]+);/gi, (match, name: string) => named[name.toLowerCase()] ?? match);
}

function duckDuckGoTarget(value: string): string | undefined {
	const decoded = decodeHtml(value);
	try {
		const redirect = new URL(decoded.startsWith("//") ? `https:${decoded}` : decoded);
		const target = redirect.hostname.endsWith("duckduckgo.com")
			? redirect.searchParams.get("uddg")
			: redirect.toString();
		return target ? safeHttpUrl(target) : undefined;
	} catch {
		return undefined;
	}
}

function parseDuckDuckGoResults(html: string): SearchResult[] {
	const matches = [
		...html.matchAll(
			/<a[^>]*class="[^"]*\bresult__a\b[^"]*"[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi,
		),
	];
	const results: SearchResult[] = [];
	for (let index = 0; index < matches.length && results.length < MAX_RESULTS; index++) {
		const match = matches[index];
		const url = duckDuckGoTarget(match[1]);
		const title = compact(decodeHtml(match[2]), 220);
		if (!url || !title) continue;
		const segmentStart = (match.index ?? 0) + match[0].length;
		const segmentEnd = matches[index + 1]?.index ?? Math.min(html.length, segmentStart + 5_000);
		const segment = html.slice(segmentStart, segmentEnd);
		const snippetMatch = segment.match(
			/class="[^"]*\bresult__snippet\b[^"]*"[^>]*>([\s\S]*?)<\/(?:a|div)>/i,
		);
		results.push({
			title,
			url,
			snippet: compact(decodeHtml(snippetMatch?.[1] || "")),
		});
	}
	return results;
}

async function searchDuckDuckGo(query: string, signal: AbortSignal): Promise<SearchResult[]> {
	const url = new URL("https://html.duckduckgo.com/html/");
	url.searchParams.set("q", query);
	const body = await fetchText(
		url.toString(),
		{
			method: "GET",
			headers: {
				"Accept": "text/html,application/xhtml+xml",
				"Accept-Language": "ru,en;q=0.7",
			},
		},
		signal,
		"DuckDuckGo",
	);
	return parseDuckDuckGoResults(body);
}

async function webSearch(query: string, signal: AbortSignal): Promise<{
	provider: string;
	results: SearchResult[];
}> {
	try {
		const results = await searchExa(query, signal);
		if (results.length > 0) return { provider: "Exa", results };
	} catch (error) {
		if (signal.aborted) throw error;
	}
	const results = await searchDuckDuckGo(query, signal);
	if (results.length === 0) throw new Error("Web search returned no results");
	return { provider: "DuckDuckGo", results };
}

/**
 * Strips a page down to the text a phone-sized context can afford.
 *
 * This is deliberately not a full Readability port. Script, style and navigation chrome carry
 * almost all of the noise, and preferring <main> or <article> when the page offers one recovers
 * most of the remaining signal for a fraction of the code a real DOM would cost.
 */
function extractReadableText(html: string): string {
	const withoutNoise = html
		.replace(/<!--[\s\S]*?-->/g, " ")
		.replace(/<(script|style|noscript|svg|template|head)\b[^>]*>[\s\S]*?<\/\1>/gi, " ")
		.replace(/<(nav|header|footer|aside|form)\b[^>]*>[\s\S]*?<\/\1>/gi, " ");
	const main = withoutNoise.match(/<(?:main|article)\b[^>]*>([\s\S]*?)<\/(?:main|article)>/i);
	const body = main?.[1]
		?? withoutNoise.match(/<body\b[^>]*>([\s\S]*?)<\/body>/i)?.[1]
		?? withoutNoise;
	const blocked = body
		.replace(/<\/(?:p|div|section|li|tr|h[1-6]|blockquote|pre)>/gi, "\n")
		.replace(/<br\s*\/?>/gi, "\n")
		.replace(/<li\b[^>]*>/gi, "\n- ");
	return decodeHtml(blocked)
		.replace(/[ \t ]+/g, " ")
		.replace(/\n\s*\n\s*\n+/g, "\n\n")
		.split("\n")
		.map((line) => line.trim())
		.join("\n")
		.trim();
}

function pageTitle(html: string): string {
	return compact(decodeHtml(html.match(/<title\b[^>]*>([\s\S]*?)<\/title>/i)?.[1] || ""), 220);
}

function boundPage(text: string): { text: string; truncated: boolean } {
	if (text.length <= MAX_PAGE_CHARS) return { text, truncated: false };
	return { text: `${text.slice(0, MAX_PAGE_CHARS).trimEnd()}…`, truncated: true };
}

/**
 * Reads one page directly, and only falls back to a rendering proxy when the direct read
 * produced too little text to be useful — a JavaScript-only page, typically. The fallback is
 * a privacy cost, not just a latency one: the proxy learns the URL. docs/security-model.md
 * records that trade, and the direct path is always attempted first so the common case never
 * leaves the deck's own fixed endpoint set.
 */
async function readPage(target: string, signal: AbortSignal): Promise<{
	provider: string;
	title: string;
	text: string;
	truncated: boolean;
}> {
	let directFailure = "";
	try {
		const html = await fetchText(
			target,
			{
				method: "GET",
				headers: {
					"Accept": "text/html,application/xhtml+xml,text/plain;q=0.9",
					"Accept-Language": "ru,en;q=0.7",
				},
			},
			signal,
		);
		const extracted = extractReadableText(html);
		if (extracted.length >= MIN_DIRECT_PAGE_CHARS) {
			const bounded = boundPage(extracted);
			return {
				provider: "direct",
				title: pageTitle(html),
				text: bounded.text,
				truncated: bounded.truncated,
			};
		}
		directFailure = "the page carried too little readable text";
	} catch (error) {
		if (signal.aborted) throw error;
		directFailure = error instanceof Error ? error.message : String(error);
	}

	const rendered = await fetchText(
		`https://r.jina.ai/${target}`,
		{ method: "GET", headers: { "Accept": "text/plain" } },
		signal,
	);
	const trimmed = rendered.trim();
	const status = /^Warning: Target URL returned error ([45]\d\d)\b/im.exec(trimmed.split("Markdown Content:", 1)[0]);
	if (status) throw new Error("Source returned HTTP " + status[1]);
	if (!trimmed) {
		throw new Error(`Не удалось прочитать страницу: ${directFailure}`);
	}
	const bounded = boundPage(trimmed);
	return {
		provider: "r.jina.ai",
		title: "",
		text: bounded.text,
		truncated: bounded.truncated,
	};
}

function queryTerms(query: string): string[] {
	return [...new Set(
		query
			.toLocaleLowerCase()
			.split(/[^\p{L}\p{N}_-]+/u)
			.map((value) => value.trim())
			.filter((value) => value.length >= 3),
	)].slice(0, 12);
}

/** Selects relevant paragraphs instead of blindly returning the first page bytes. */
export function relevantPageText(text: string, query: string): string {
	const terms = queryTerms(query);
	if (terms.length === 0) {
		return text.length <= MAX_PAGE_CHARS
			? text
			: `${text.slice(0, MAX_PAGE_CHARS).trimEnd()}…`;
	}
	const chunks = text
		.split(/\n\s*\n|(?<=\.)\s+(?=[\p{Lu}\d])/u)
		.map((value, index) => ({ value: value.trim(), index }))
		.filter(({ value }) => value.length >= 40)
		.map((chunk) => ({
			...chunk,
			score: terms.reduce((total, term) => {
				const folded = chunk.value.toLocaleLowerCase();
				return total + (folded.includes(term) ? 1 : 0);
			}, 0),
		}));
	const ranked = chunks
		.filter(({ score }) => score > 0)
		.sort((left, right) => right.score - left.score || left.index - right.index)
		.slice(0, 8)
		.sort((left, right) => left.index - right.index);
	const selected = ranked.length > 0 ? ranked : chunks.slice(0, 4);
	let output = "";
	for (const { value } of selected) {
		if (output.length + value.length + 2 > MAX_RESEARCH_PAGE_CHARS) break;
		output += `${output ? "\n\n" : ""}${value}`;
	}
	if (!output) output = text.slice(0, MAX_RESEARCH_PAGE_CHARS).trimEnd();
	return output.length < text.length ? `${output}…` : output;
}

function cacheGet(key: string): ResearchResult | undefined {
	const cached = researchCache.get(key);
	if (!cached) return undefined;
	if (cached.expiresAt <= Date.now()) {
		researchCache.delete(key);
		return undefined;
	}
	researchCache.delete(key);
	researchCache.set(key, cached);
	return {
		text: cached.result.text,
		details: { ...cached.result.details, cached: true },
	};
}

function cachePut(key: string, result: ResearchResult, ttlMs = RESEARCH_CACHE_TTL_MS): void {
	researchCache.delete(key);
	researchCache.set(key, { expiresAt: Date.now() + ttlMs, result });
	while (researchCache.size > MAX_RESEARCH_CACHE_ENTRIES) {
		const oldest = researchCache.keys().next().value as string | undefined;
		if (oldest === undefined) break;
		researchCache.delete(oldest);
	}
}

// Cache only bounded page text. Each query selects its own excerpts. Do not share
// in-flight fetches: one tool call must never cancel a different caller's request.
async function loadPage(target: string, signal: AbortSignal) {
	signal.throwIfAborted();
	const hit = pageCache.get(target);
	if (hit && hit.expiresAt > Date.now()) {
		return { page: hit.page, cached: true };
	}
	pageCache.delete(target);
	return { page: await readPage(target, signal), cached: false };
}

function rememberPage(target: string, page: PageResult): void {
	pageCache.delete(target);
	pageCache.set(target, { page, expiresAt: Date.now() + PAGE_CACHE_TTL_MS });
	if (pageCache.size > MAX_PAGE_CACHE_ENTRIES) {
		const oldest = pageCache.keys().next().value;
		if (oldest !== undefined) pageCache.delete(oldest);
	}
}

async function researchUrl(target: string, signal: AbortSignal): Promise<ResearchResult> {
	const { page, cached } = await loadPage(target, signal);
	signal.throwIfAborted();
	if (!cached) rememberPage(target, page);
	return {
		text: formatPage(target, page),
		details: {
			mode: "url",
			provider: page.provider,
			characters: page.text.length,
			truncated: page.truncated,
			sources: [{ title: compact(page.title, 160), url: target }],
			excerpts: [compact(page.text, 320)],
			cached,
		},
	};
}

const VERIFY = /сравн|сопостав|провер|свер[ьик]|подтвер|верифиц|фактчек|нескольк|compar|contrast|verif|corroborat|confirm|check|validat|\b(?:vs|versus|two|multiple)\b|(?:дв[ауе]\p{L}*|2)\s+(?:независим\p{L}*\s+)?(?:источник|sources)/iu;

async function researchQuery(
	query: string,
	maxSources: number,
	signal: AbortSignal,
	verify: boolean,
	caller?: AbortSignal,
): Promise<ResearchResult> {
	const key = `query:${maxSources}:${query.toLocaleLowerCase()}`;
	const cached = cacheGet(key);
	if (cached && (!verify || cached.details.readCount === maxSources)) return cached;
	const search = await webSearch(query, signal);
	const seen = new Set<string>();
	const unique = search.results.filter(({ url }) => {
		const key = url.split("#", 1)[0];
		if (seen.has(key)) return false;
		seen.add(key);
		return true;
	});
	const selected = unique.slice(0, maxSources);
	// A successful page starts the grace period. Verification keeps the whole deadline.
	const grace = !verify && selected.length > 1 ? new AbortController() : undefined;
	const pageSignal = grace ? AbortSignal.any([signal, grace.signal]) : signal;
	let timer: ReturnType<typeof setTimeout> | undefined;
	const pages = await Promise.all(selected.map(async (item) => {
		try {
			const { page, cached } = await loadPage(item.url, pageSignal);
			if (grace && !timer && !pageSignal.aborted) timer = setTimeout(() => grace.abort(), 1500);
			return { item, page, cached };
		} catch (error) {
			caller?.throwIfAborted();
			return {
				item,
				error: pageSignal.aborted ? "Истекло время ожидания" : String(error),
			};
		}
	})).finally(() => clearTimeout(timer));
	caller?.throwIfAborted();
	const readUrls = pages.filter(entry => entry.page !== undefined).map(entry => entry.item.url);
	const readCount = readUrls.length;
	if (!readCount) signal.throwIfAborted();
	const expected = verify ? maxSources : selected.length;
	const partial = readCount < expected;
	const lines = [
		`Провайдер поиска: ${search.provider}. Прочитано источников: ${readCount} из ${expected}.`,
	];
	if (partial) lines.push("Неполный результат. Укажи ограничение в ответе.");
	// Keep the links together before the phone trims the middle of long excerpts.
	pages.forEach(({ item, page }, i) =>
		lines.push(`[${i + 1}] ${page ? "URL" : "Не прочитано"}: ${item.url}`));
	lines.push(`Запрос: ${query}`);
	// Indexed by the attempted source. Never present a search snippet as page text.
	const excerpts: string[] = [];
	for (let index = 0; index < pages.length; index++) {
		const entry = pages[index];
		lines.push("", `Источник ${index + 1}: ${entry.item.title}`);
		if (entry.page) {
			if (!entry.cached) rememberPage(entry.item.url, entry.page);
			const passage = relevantPageText(entry.page.text, query);
			excerpts[index] = compact(passage, 320);
			lines.push(`Способ чтения: ${entry.page.provider}.`, "", passage);
		} else {
			excerpts[index] = "";
			lines.push(`Страница не прочитана: ${entry.error}`);
			if (entry.item.snippet) lines.push(`Поисковый фрагмент: ${entry.item.snippet}`);
		}
	}
	const remaining = unique.slice(selected.length, MAX_RESULTS);
	if (remaining.length > 0) {
		lines.push("", "Дополнительные результаты:");
		for (const item of remaining) {
			lines.push(`- ${item.title} — ${item.url}${item.snippet ? ` — ${item.snippet}` : ""}`);
		}
	}
	lines.push("", readCount === 0
		? "Страницы прочитать не удалось. Используй только результаты поиска и укажи это ограничение в ответе."
		: "Ответь по прочитанным данным и укажи использованные URL.");
	const result = {
		text: lines.join("\n"),
		details: {
			mode: "query",
			provider: search.provider,
			resultCount: unique.length,
			partial,
			readCount,
			readUrls,
			sources: pages.map(({ item }) => ({ title: item.title, url: item.url })),
			attemptedCount: selected.length,
			expectedCount: expected,
			excerpts,
			otherSources: remaining.map(({ title, url }) => ({ title, url })),
			cached: false,
		},
	};
	if (readCount > 0 && !partial) cachePut(key, result);
	return result;
}

function formatPage(
	target: string,
	page: { provider: string; title: string; text: string; truncated: boolean },
): string {
	const lines = [`URL: ${target}`, `Способ чтения: ${page.provider}.`];
	if (page.title) lines.push(`Заголовок: ${page.title}`);
	if (page.truncated) {
		lines.push(`Показаны первые ${MAX_PAGE_CHARS} символов страницы.`);
	}
	lines.push("", page.text, "", "Отвечай по этому тексту и укажи URL как источник.");
	return lines.join("\n");
}

async function jsonRequest(url: URL, signal?: AbortSignal): Promise<any> {
	const body = await fetchText(
		url.toString(),
		{ method: "GET", headers: { "Accept": "application/json" } },
		requestSignal(signal),
	);
	try {
		return JSON.parse(body);
	} catch {
		throw new Error("Weather provider returned malformed JSON");
	}
}

function weatherDescription(code: unknown): string {
	if (typeof code !== "number") return "условия не указаны";
	if (code === 0) return "ясно";
	if (code <= 3) return "переменная облачность";
	if (code === 45 || code === 48) return "туман";
	if (code >= 51 && code <= 57) return "морось";
	if (code >= 61 && code <= 67) return "дождь";
	if (code >= 71 && code <= 77) return "снег";
	if (code >= 80 && code <= 82) return "ливни";
	if (code >= 85 && code <= 86) return "снегопад";
	if (code >= 95) return "гроза";
	return "условия не указаны";
}

function number(value: unknown, suffix: string): string {
	return typeof value === "number" && Number.isFinite(value)
		? `${Math.round(value * 10) / 10}${suffix}`
		: "нет данных";
}

/** Generates normalized fallbacks when a small model passes an inflected Russian city name (e.g. "в Москве"). */
export function weatherLocationCandidates(location: string): string[] {
	const cleaned = location
		.trim()
		.replace(/^(?:в|во|in|at)\s+/iu, "")
		.replace(/^[«"'(\s]+|[»"').,;:!?\s]+$/gu, "")
		.trim();
	const result: string[] = [];
	const push = (value: string) => {
		const normalized = value.trim();
		if (normalized && !result.includes(normalized)) result.push(normalized);
	};
	push(cleaned || location.trim());
	if (cleaned.length >= 5 && /[а-яё]/iu.test(cleaned)) {
		if (/е$/iu.test(cleaned)) {
			push(`${cleaned.slice(0, -1)}а`);
			push(cleaned.slice(0, -1));
		} else if (/и$/iu.test(cleaned)) {
			push(`${cleaned.slice(0, -1)}ь`);
			push(`${cleaned.slice(0, -1)}я`);
		}
	}
	return result;
}

async function geocodePlace(location: string, signal?: AbortSignal): Promise<any> {
	const candidates = weatherLocationCandidates(location);
	for (const candidate of candidates) {
		for (const language of ["ru", "en"] as const) {
			const geocoding = new URL("https://geocoding-api.open-meteo.com/v1/search");
			geocoding.searchParams.set("name", candidate);
			geocoding.searchParams.set("count", "1");
			geocoding.searchParams.set("language", language);
			geocoding.searchParams.set("format", "json");
			const placeData = await jsonRequest(geocoding, signal);
			const place = Array.isArray(placeData?.results) ? placeData.results[0] : undefined;
			if (
				place
				&& typeof place.latitude === "number"
				&& typeof place.longitude === "number"
			) {
				return place;
			}
			// Only try English language fallback on the first candidate to keep latency bounded.
			if (candidate !== candidates[0]) break;
		}
	}
	return undefined;
}

async function lookupWeather(location: string, signal?: AbortSignal): Promise<ResearchResult> {
	const cacheKey = `weather:${location.toLocaleLowerCase()}`;
	const cached = cacheGet(cacheKey);
	if (cached) return cached;

	const place = await geocodePlace(location, signal);
	if (!place) {
		throw new Error(`Место не найдено: ${location}`);
	}

	const forecastUrl = new URL("https://api.open-meteo.com/v1/forecast");
	forecastUrl.searchParams.set("latitude", String(place.latitude));
	forecastUrl.searchParams.set("longitude", String(place.longitude));
	forecastUrl.searchParams.set(
		"current",
		"temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m",
	);
	forecastUrl.searchParams.set(
		"daily",
		"temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code",
	);
	forecastUrl.searchParams.set("timezone", String(place.timezone || "auto"));
	forecastUrl.searchParams.set("forecast_days", "3");
	const forecast = await jsonRequest(forecastUrl, signal);
	const current = forecast?.current ?? {};
	const daily = forecast?.daily ?? {};
	const placeLabel = [place.name, place.admin1, place.country]
		.filter((value, index, values) => value && values.indexOf(value) === index)
		.join(", ");

	const lines = [
		`Источник: Open-Meteo. Место: ${placeLabel || location}.`,
		`Актуально на ${current.time || "неизвестное время"} (${forecast.timezone || place.timezone || "local"}).`,
		`Сейчас: ${weatherDescription(current.weather_code)}, ${number(current.temperature_2m, " °C")}; ощущается как ${number(current.apparent_temperature, " °C")}.`,
		`Влажность: ${number(current.relative_humidity_2m, "%")}; ветер: ${number(current.wind_speed_10m, " км/ч")}; осадки: ${number(current.precipitation, " мм")}.`,
		"Прогноз:",
	];
	const dates = Array.isArray(daily.time) ? daily.time : [];
	for (let index = 0; index < Math.min(3, dates.length); index++) {
		lines.push(
			`${dates[index]}: ${weatherDescription(daily.weather_code?.[index])}; `
				+ `${number(daily.temperature_2m_min?.[index], " °C")}…`
				+ `${number(daily.temperature_2m_max?.[index], " °C")}; `
				+ `вероятность осадков до ${number(daily.precipitation_probability_max?.[index], "%")}.`,
		);
	}
	lines.push(`URL: ${forecastUrl.toString()}`);
	const result: ResearchResult = {
		text: lines.join("\n"),
		details: { provider: "Open-Meteo", location, cached: false },
	};
	cachePut(cacheKey, result, WEATHER_CACHE_TTL_MS);
	return result;
}

export default function pideckWebTools(pi: ExtensionAPI) {
	let verify = false;
	pi.on?.("before_agent_start", ({ prompt }) => { verify = VERIFY.test(prompt); });
	pi.registerTool({
		name: "web_research",
		label: "Web research",
		description:
			"Research a live-web query or read one URL in a single bounded call, returning source URLs and relevant page excerpts. "
			+ "For a direct question call it once, then answer concisely and cite the URLs.",
		parameters: Type.Object({
			request: Type.String({
				description: "A focused search query or one exact http/https URL",
				minLength: 1,
				maxLength: MAX_URL_CHARS,
			}),
			maxSources: Type.Optional(Type.Integer({
				description: "Search results to read; use 1 for a narrow fact and 2 for verification",
				minimum: 1,
				maximum: 2,
			})),
		}),
		async execute(_toolCallId, params, signal) {
			signal?.throwIfAborted();
			const request = String(params.request ?? "").trim();
			if (!request || request.length > MAX_URL_CHARS) {
				throw new Error("Web research request is empty or too long");
			}
			const target = safeHttpUrl(request);
			if (!target && request.length > MAX_QUERY_CHARS) {
				throw new Error("Search query is too long");
			}
			const requestedSources = Number(params.maxSources ?? 2);
			const maxSources = Number.isInteger(requestedSources)
				? Math.max(1, Math.min(2, requestedSources))
				: 2;
			// One deadline covers search, page reads, and any fallback.
			const deadline = requestSignal(signal);
			const result = target
				? await researchUrl(target, deadline)
				: await researchQuery(request, maxSources, deadline,
					verify || VERIFY.test(request) || Number(params.maxSources) === 2, signal);
			signal?.throwIfAborted();
			if (!result.details.partial) deadline.throwIfAborted();
			return {
				content: [{ type: "text", text: result.text }],
				details: result.details,
			};
		},
	});

	pi.registerTool({
		name: "weather",
		label: "Weather",
		description:
			"Get current weather and a compact three-day forecast for a named place from Open-Meteo. "
			+ "For a direct weather question call it once, then answer concisely from its result; the source is Open-Meteo.",
		parameters: Type.Object({
			location: Type.String({
				description: "City or place name, for example Москва",
				minLength: 1,
				maxLength: 160,
			}),
		}),
		async execute(_toolCallId, params, signal) {
			const location = String(params.location ?? "").trim();
			if (!location || location.length > 160) {
				throw new Error("Weather location is empty or too long");
			}
			const result = await lookupWeather(location, signal);
			return {
				content: [{ type: "text", text: result.text }],
				details: result.details,
			};
		},
	});
}

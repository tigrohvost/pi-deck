/**
 * Keeps Qwen's bounded reasoning for hard agent work without charging every turn for it.
 *
 * The managed provider uses Pi's qwen-chat-template compatibility, so changing Pi's thinking
 * level produces llama.cpp's request-local chat_template_kwargs.enable_thinking flag and keeps
 * preserve_thinking enabled for tool-call continuity. A normal input chooses once for the whole
 * turn. The pinned LFM3 repair profile can refine the budget after a tool result.
 */

import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

export type AdaptiveThinkingLevel = "off" | "low";

const INTERNAL_RETRY_PREFIX = "[[PI//DECK:ANSWER_RETRY]]\n";

const FAST_OVERRIDE_CUES = [
	"без размышлений",
	"не размышляй",
	"ответь быстро",
	"только краткий ответ",
	"without thinking",
	"do not think",
	"answer quickly",
	"short answer only",
] as const;

const DEEP_OVERRIDE_CUES = [
	"подумай глубоко",
	"тщательно проанализируй",
	"глубокий анализ",
	"think deeply",
	"analyze thoroughly",
	"deep analysis",
] as const;

const COMPLEX_AGENT_CUES = [
	"исправ",
	"почини",
	"реализ",
	"примени",
	"добав",
	"создай",
	"измени",
	"удали",
	"обнови",
	"замени",
	"переимен",
	"перепиш",
	"внеси измен",
	"отрефактор",
	"рефактор",
	"отлад",
	"диагност",
	"найди причину",
	"разберись почему",
	"архитектур",
	"запусти тест",
	"прогони тест",
	"fix ",
	"repair ",
	"implement ",
	"apply ",
	"add ",
	"create ",
	"change ",
	"update ",
	"delete ",
	"remove ",
	"rename ",
	"rewrite ",
	"make the change",
	"refactor",
	"debug",
	"diagnos",
	"root cause",
	"architecture",
	"run the test",
	"run tests",
] as const;

function normalizedInput(text: string): string {
	const withoutRetry = text.startsWith(INTERNAL_RETRY_PREFIX)
		? text.slice(INTERNAL_RETRY_PREFIX.length)
		: text;
	return withoutRetry.toLocaleLowerCase().replace(/\s+/g, " ").trim();
}

/** Pure classifier kept deliberately narrow: ambiguous/direct work stays FAST. */
export function adaptiveThinkingLevel(
	text: string,
	agentMode: "chat" | "agent",
): AdaptiveThinkingLevel {
	if (agentMode === "chat") return "off";
	const candidate = normalizedInput(text);
	if (FAST_OVERRIDE_CUES.some((cue) => candidate.includes(cue))) return "off";
	if (DEEP_OVERRIDE_CUES.some((cue) => candidate.includes(cue))) return "low";
	if (COMPLEX_AGENT_CUES.some((cue) => candidate.includes(cue))) return "low";
	return "off";
}

function configuredMode(): "chat" | "agent" {
	const mode = process.env.PIDECK_AGENT_MODE;
	if (mode === "chat" || mode === "agent") return mode;
	throw new Error("PI//DECK adaptive thinking has no valid agent mode");
}

function adaptiveEnabled(): boolean {
	const value = process.env.PIDECK_ADAPTIVE_THINKING;
	if (value === "1") return true;
	if (value === "0" || value === undefined) return false;
	throw new Error("PI//DECK adaptive thinking flag is invalid");
}

function adaptiveBudgetEnabled(): boolean {
	return process.env.PIDECK_ADAPTIVE_REASONING_BUDGET === "1";
}

function parsedBudget(envName: string, fallback: number): number {
	const raw = process.env[envName];
	if (raw === undefined || raw.trim() === "") return fallback;
	const value = Number(raw);
	return Number.isSafeInteger(value) && value >= 0 && value <= 4096 ? value : fallback;
}

export function adaptiveReasoningBudget(
	level: AdaptiveThinkingLevel,
	fastBudget = 0,
	deepBudget = 256,
): number {
	return level === "off" ? fastBudget : deepBudget;
}

const LFM3_SHA = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452";
const EDIT_CUES = ["исправ", "почини", "измени", "замени", "переимен", "внеси измен",
	"fix ", "repair ", "change ", "replace ", "rename ", "make the change"];
const ANALYSIS_CUES = ["архитектур", "диагност", "причин", "разберись", "рефактор", "объясни",
	"architect", "diagnos", "root cause", "refactor", "explain"];
type RepairPhase = "normal" | "start" | "edit" | "verify" | "recovery" | "done";

function isDirectEdit(text: string) {
	const value = normalizedInput(text);
	return EDIT_CUES.some(cue => value.includes(cue))
		&& ![...DEEP_OVERRIDE_CUES, ...ANALYSIS_CUES].some(cue => value.includes(cue));
}

function afterTool(phase: RepairPhase, tool: string, error: boolean, details: unknown): RepairPhase {
	if (phase === "normal") return phase;
	const data = details as { status?: unknown; receipt?: {status?: string; exitCode?: number} } | undefined;
	if (error || (typeof data?.status === "number" && data.status !== 0)) return "recovery";
	if (tool === "run_tests") {
		return data?.receipt?.status === "passed" && data.receipt.exitCode === 0 ? "done" : "recovery";
	}
	if (phase === "recovery") return phase;
	if (tool === "read") return "edit";
	if (tool === "pideck_edit_text" || tool === "edit") return "verify";
	return "normal";
}

export default function pideckAdaptiveThinking(pi: ExtensionAPI) {
	const mode = configuredMode();
	const enabled = adaptiveEnabled();
	const budgetEnabled = adaptiveBudgetEnabled();
	const fastBudget = parsedBudget("PIDECK_FAST_REASONING_BUDGET", 0);
	const deepBudget = parsedBudget("PIDECK_DEEP_REASONING_BUDGET", 256);
	const staged = budgetEnabled && mode === "agent" && process.env.PIDECK_MODEL_SHA256 === LFM3_SHA;
	let phase: RepairPhase = "normal";
	let turnLevel: AdaptiveThinkingLevel = mode === "chat" ? "off" : "low";

	pi.on("session_start", () => {
		phase = "normal";
		turnLevel = mode === "chat" ? "off" : "low";
		if (enabled) pi.setThinkingLevel(turnLevel);
	});

	pi.on("input", (event) => {
		if (!enabled && !budgetEnabled) return { action: "continue" } as const;
		const isRetry = event.text.startsWith(INTERNAL_RETRY_PREFIX);
		if (staged) {
			// A correction or internal retry may have a different intent. Preserve the full allowance.
			phase = isRetry || event.streamingBehavior !== undefined ? "recovery"
				: isDirectEdit(event.text) ? "start" : "normal";
		}
		if (!isRetry) {
			const requested = adaptiveThinkingLevel(event.text, mode);
			turnLevel = event.streamingBehavior !== undefined && turnLevel === "low"
				? "low"
				: requested;
		}
		if (enabled) pi.setThinkingLevel(turnLevel);
		return { action: "continue" } as const;
	});

	if (staged) pi.on("tool_result", (event) => {
		phase = afterTool(phase, event.toolName, event.isError, event.details);
	});

	pi.on("before_provider_request", (event) => {
		if (!budgetEnabled) return undefined;
		if (
			typeof event.payload !== "object"
			|| event.payload === null
			|| Array.isArray(event.payload)
		) {
			return undefined;
		}
		const payload = event.payload as Record<string, unknown>;
		let budget = adaptiveReasoningBudget(turnLevel, fastBudget, deepBudget);
		if (staged && turnLevel === "low" && Array.isArray(payload.tools) && payload.tools.length > 0) {
			if (phase === "start" || phase === "verify" || phase === "done") budget = fastBudget;
			if (phase === "edit") budget = Math.min(96, deepBudget);
		}
		return { ...payload, reasoning_budget_tokens: budget };
	});
}

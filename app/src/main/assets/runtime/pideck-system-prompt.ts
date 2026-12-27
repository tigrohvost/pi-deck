/**
 * Applies PI//DECK's private custom system prompt at Pi's final per-turn hook.
 *
 * The Python supervisor validates and writes the prompt before Pi starts. This extension repeats
 * the hash/size check inside the Node process and then applies the text after Pi has assembled
 * project context. That makes append mode reliably last, while replace mode is an honest complete
 * replacement. Prompt text never travels in argv or environment variables.
 */

import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";

import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

const MAX_SYSTEM_PROMPT_BYTES = 16 * 1024;
const CHAT_GUIDANCE = `You are PI//DECK's local assistant on this Android phone.
Answer the request directly, in the user's language. Be concise unless detail is requested.
Chat mode has no tools: do not claim to inspect files, run commands, or fetch current data.`;
/**
 * Short permanent rules for the always-present core tools. Identity, language, paths and honest
 * reporting live in the base prompt; optional tools (web, weather, whole-line edits) carry their
 * own guidance in their descriptions, so a session without them never pays for it.
 */
const MOBILE_AGENT_GUIDANCE = `Use only allowed tools. They handle permissions. Correct errors once, never repeat an identical failed call. Answer on terminal results.
Use code_nav instead of shell discovery. read shows numbered lines. For outlines, read the needed offset/limit. Prefetched files count as read.
pideck_edit_text needs unique literal oldText from current file content. Omit line| or line:hash| prefixes.`;
const TARKH_SHA = "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";
const TARKH_AGENT_GUIDANCE = `Use allowed tools only, never repeat an identical failed call.
Find via code_nav. read shows numbered lines. For outlines use offset/limit.
pideck_edit_text: unique literal oldText from current reads, omit line/hash prefixes.`;
const MOBILE_READ_ONLY_GUIDANCE = `Read-only. Use only allowed tools. Never claim edits or test runs. Correct errors once, never repeat an identical failed call. Answer on terminal results.
Use code_nav instead of shell discovery. read shows numbered lines. For outlines, read the needed offset/limit.`;

type PromptSettings = {
	mode: "append" | "replace";
	text: string;
};

function configuredAgentMode(): "chat" | "agent" {
	const mode = process.env.PIDECK_AGENT_MODE;
	if (mode === "chat" || mode === "agent") return mode;
	throw new Error("PI//DECK system prompt has no valid agent mode");
}

function configuredAccessProfile(): string | undefined {
	return process.env.PIDECK_ACCESS_PROFILE;
}

export function composeManagedPrompt(
	agentMode: "chat" | "agent",
	basePrompt: string,
	settings: PromptSettings | undefined,
	accessProfile?: string,
	modelSha?: string,
): string {
	if (settings?.mode === "replace") return settings.text;
	// Preserve the original base for custom append mode and keep the prefix stable across turns.
	const compact = modelSha === TARKH_SHA && !settings
		&& (accessProfile === "confirm_changes" || accessProfile === "autonomous");
	const tests = accessProfile === "confirm_changes"
		? "For requested tests call pideck_bash(command) with the exact path. Android approval required. On denial stop and report remaining work."
		: compact ? "After edits run_tests runs the exact test. Finish on pass or terminal result. If blocked report remaining work."
		: "run_tests runs the exact test after edits. Trust its verdict and finish on success. If blocked, report changes and remaining work.";
	const guidance = accessProfile === "read_only" ? MOBILE_READ_ONLY_GUIDANCE
		: (compact ? TARKH_AGENT_GUIDANCE : MOBILE_AGENT_GUIDANCE) + "\n" + tests;
	const managedBase = agentMode === "chat"
		? CHAT_GUIDANCE
		: [basePrompt, guidance].filter(Boolean).join("\n\n");
	return [managedBase, settings?.text].filter(Boolean).join("\n\n");
}

function loadPromptSettings(): PromptSettings | undefined {
	const mode = process.env.PIDECK_SYSTEM_PROMPT_MODE;
	if (mode === undefined || mode === "default") return undefined;
	if (mode !== "append" && mode !== "replace") {
		throw new Error("PI//DECK system prompt mode is invalid");
	}

	const path = process.env.PIDECK_SYSTEM_PROMPT_PATH;
	const expectedHash = process.env.PIDECK_SYSTEM_PROMPT_SHA256;
	const expectedBytes = Number(process.env.PIDECK_SYSTEM_PROMPT_BYTES);
	if (
		!path
		|| !expectedHash?.match(/^[0-9a-f]{64}$/)
		|| !Number.isSafeInteger(expectedBytes)
		|| expectedBytes <= 0
		|| expectedBytes > MAX_SYSTEM_PROMPT_BYTES
	) {
		throw new Error("PI//DECK system prompt metadata is invalid");
	}

	const content = readFileSync(path);
	const actualHash = createHash("sha256").update(content).digest("hex");
	if (
		content.length !== expectedBytes
		|| content.includes(0)
		|| actualHash !== expectedHash
	) {
		throw new Error("PI//DECK system prompt failed integrity verification");
	}
	return { mode, text: content.toString("utf8") };
}

export default function pideckSystemPrompt(pi: ExtensionAPI) {
	const settings = loadPromptSettings();
	const agentMode = configuredAgentMode();
	const accessProfile = configuredAccessProfile();
	const modelSha = process.env.PIDECK_MODEL_SHA256;

	pi.on("before_agent_start", (event) => ({
		systemPrompt: composeManagedPrompt(agentMode, event.systemPrompt, settings, accessProfile, modelSha),
	}));
}

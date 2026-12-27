/** Bounded project execution. Stdout/exit zero alone never proves tests ran. */
import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, realpathSync, writeFileSync } from "node:fs";
import { dirname, join, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { Type } from "typebox";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

const MAX_CAPTURE = 64 * 1024;
const RUNNER = join(dirname(fileURLToPath(import.meta.url)), "pideck-test-runner.py");
const states = new Set(["passed", "failed", "no_tests", "unsupported", "timed_out", "cancelled", "output_limit", "infra_error"]);
const sharedKey = Symbol.for("pideck.test-receipts.v1");
const shared = ((globalThis as any)[sharedKey] ??= { operationId: randomUUID() });
const digest = (value: string | Buffer) => createHash("sha256").update(value).digest("hex");
const FILE_DIGEST_CACHE_MAX = 4096;
const FILE_DIGEST_MTIME_SAFETY_NS = 20_000_000n;
const fileDigestCache = new Map<string, { dev: bigint; ino: bigint; size: bigint; mtimeNs: bigint; ctimeNs: bigint; hash: string }>();

function cachedFileDigest(path: string, stat: ReturnType<typeof lstatSync>): string {
    const nowNs = BigInt(Date.now()) * 1_000_000n;
    const dev = BigInt(stat.dev), ino = BigInt(stat.ino), size = BigInt(stat.size);
    const mtimeNs = BigInt((stat as { mtimeNs?: bigint }).mtimeNs ?? Math.trunc(stat.mtimeMs * 1e6));
    const ctimeNs = BigInt((stat as { ctimeNs?: bigint }).ctimeNs ?? Math.trunc(stat.ctimeMs * 1e6));
    const safeToCache = nowNs - mtimeNs >= FILE_DIGEST_MTIME_SAFETY_NS && nowNs - ctimeNs >= FILE_DIGEST_MTIME_SAFETY_NS;
    const cached = safeToCache ? fileDigestCache.get(path) : undefined;
    if (cached && cached.dev === dev && cached.ino === ino && cached.size === size
        && cached.mtimeNs === mtimeNs && cached.ctimeNs === ctimeNs) {
        return cached.hash;
    }
    const hash = digest(readFileSync(path));
    if (safeToCache) {
        if (fileDigestCache.size >= FILE_DIGEST_CACHE_MAX) fileDigestCache.clear();
        fileDigestCache.set(path, { dev, ino, size, mtimeNs, ctimeNs, hash });
    }
    return hash;
}

function utf8HeadBounded(text: string, maxBytes: number): string {
    const buf = Buffer.from(text, "utf8");
    if (buf.length <= maxBytes) return text;
    let end = maxBytes;
    while (end > 0 && (buf[end] & 0xc0) === 0x80) end -= 1;
    return buf.subarray(0, end).toString("utf8");
}

function utf8TailBounded(text: string, maxBytes: number): string {
    const buf = Buffer.from(text, "utf8");
    if (buf.length <= maxBytes) return text;
    let start = Math.max(0, buf.length - maxBytes);
    while (start < buf.length && (buf[start] & 0xc0) === 0x80) start += 1;
    return buf.subarray(start).toString("utf8");
}

const JS_TEST_FILE = /\.(?:test|spec)\.(?:js|mjs|cjs)$/iu;
const SNAPSHOT_SKIP_DIRS = new Set([".git", "__pycache__", ".pytest_cache", "node_modules", ".venv", ".gradle"]);

export type TestReceipt = {
    schemaVersion: 1; receiptId: string; operationId: string; workspaceId: string;
    snapshotId: string | null; currentSnapshotId: string | null;
    runner: { name: string; version: string | null }; invocationFingerprint: string;
    selection: { path: string; expression: string };
    selected: number | null; passed: number | null; failed: number | null; skipped: number | null;
    status: string; terminationReason: string; exitCode: number | null; durationMs: number;
    artifactId: string | null;
};

/** Oversized, symlinked or unreadable trees have an explicitly unknown snapshot. */
export function workspaceSnapshot(cwd: string): string | null {
    try {
        const hash = createHash("sha256");
        let files = 0, bytes = 0;
        function visit(directory: string, prefix: string): void {
            for (const name of readdirSync(directory).sort()) {
                if (SNAPSHOT_SKIP_DIRS.has(name)) continue;
                const path = join(directory, name), relative = prefix + name, stat = lstatSync(path, { bigint: true });
                if (stat.isSymbolicLink()) throw new Error("symlink");
                if (stat.isDirectory()) { visit(path, relative + "/"); continue; }
                if (!stat.isFile() || ++files > 2048 || (bytes += Number(stat.size)) > 16 * 1024 * 1024) throw new Error("bound");
                hash.update(relative).update("\0").update(cachedFileDigest(path, stat as unknown as ReturnType<typeof lstatSync>)).update("\0");
            }
        }
        visit(realpathSync(cwd), "");
        return hash.digest("hex");
    } catch { return null; }
}

export function currentTestOperation(cwd: string): string {
    try {
        if (process.env.PIDECK_HOME) {
            const value = JSON.parse(readFileSync(join(process.env.PIDECK_HOME, "active-operation.json"), "utf8"));
            if (value.schemaVersion === 1 && value.workspace === realpathSync(cwd)
                && /^[0-9a-f-]{36}$/u.test(value.operationId)) return value.operationId;
        }
    } catch { /* Direct Pi use has no Android bridge operation. */ }
    return shared.operationId;
}

export function currentReceipt(value: unknown, cwd: string): value is TestReceipt {
    const receipt = value as Partial<TestReceipt> | undefined;
    try {
        return receipt?.schemaVersion === 1 && receipt.terminationReason === "exited"
            && receipt.operationId === currentTestOperation(cwd) && receipt.workspaceId === digest(realpathSync(cwd))
            && typeof receipt.snapshotId === "string" && receipt.snapshotId === receipt.currentSnapshotId
            && receipt.snapshotId === workspaceSnapshot(cwd);
    } catch { return false; }
}

export function currentPassedReceipt(value: unknown, cwd: string): value is TestReceipt {
    const receipt = value as Partial<TestReceipt> | undefined;
    return currentReceipt(value, cwd) && receipt!.status === "passed" && receipt!.exitCode === 0
        && typeof receipt.selected === "number" && receipt.selected > 0
        && typeof receipt.passed === "number" && receipt.passed > 0 && receipt.failed === 0;
}

type Outcome = { exitCode: number | null; termination: string; output: string; facts?: Record<string, any> };
function run(cwd: string, target: string, expr: string, signal?: AbortSignal): Promise<Outcome> {
    if (signal?.aborted) return Promise.resolve({ exitCode: null, termination: "cancelled", output: "" });
    return new Promise((done) => {
        const child = spawn(process.env.PIDECK_RUN_TESTS_PYTHON || "python3", ["-u", RUNNER, target, expr], {
            cwd, detached: process.platform !== "win32", env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" },
            stdio: ["ignore", "pipe", "pipe", "pipe"],
        });
        const chunks: Buffer[] = [];
        let bytes = 0, receipt = "", termination = "exited", settled = false;
        let escalation: ReturnType<typeof setTimeout> | undefined;
        const kill = (force: boolean) => {
            try {
                if (child.pid && process.platform !== "win32") process.kill(-child.pid, force ? "SIGKILL" : "SIGTERM");
                else child.kill(force ? "SIGKILL" : "SIGTERM");
            } catch { /* The process group has already exited. */ }
        };
        const stop = (reason: string) => {
            if (termination !== "exited") return;
            termination = reason; kill(false);
            escalation = setTimeout(() => kill(true), 250);
        };
        const abort = () => stop("cancelled");
        const timeout = Math.max(100, Math.min(120_000, Number(process.env.PIDECK_RUN_TESTS_TIMEOUT_MS) || 120_000));
        const timer = setTimeout(() => stop("timed_out"), timeout);
        signal?.addEventListener("abort", abort, { once: true });
        if (signal?.aborted) abort();
        const collect = (chunk: Buffer) => {
            const room = MAX_CAPTURE - bytes;
            chunks.push(chunk.subarray(0, Math.max(0, room))); bytes += Math.min(chunk.length, Math.max(0, room));
            if (chunk.length > room) stop("output_limit");
        };
        child.stdout!.on("data", collect); child.stderr!.on("data", collect);
        child.stdio[3]!.on("data", (chunk: Buffer) => {
            if (receipt.length + chunk.length > 4096) stop("output_limit");
            else receipt += chunk.toString("utf8");
        });
        const finish = (exitCode: number | null) => {
            if (settled) return;
            settled = true; clearTimeout(timer); signal?.removeEventListener("abort", abort);
            if (termination !== "exited") kill(true);
            if (escalation) clearTimeout(escalation);
            let facts;
            try { facts = JSON.parse(receipt); } catch { /* Missing receipt is never success. */ }
            done({ exitCode, termination, output: Buffer.concat(chunks).toString("utf8"), facts });
        };
        child.on("error", (error) => {
            termination = "spawn_error"; collect(Buffer.from(error.message));
            if (!child.pid) finish(null);
        });
        child.on("close", (code, killedBy) => {
            if (killedBy && termination === "exited") termination = "signal";
            finish(code);
        });
    });
}

function artifact(output: string): string | null {
    try {
        if (!process.env.PIDECK_HOME) return null;
        const directory = join(process.env.PIDECK_HOME, "test-results"), id = digest(output);
        mkdirSync(directory, { recursive: true, mode: 0o700 });
        // Preserve existing evidence; explicitly stop retaining new output at the quota.
        if (readdirSync(directory).length >= 64) return null;
        writeFileSync(join(directory, id + ".txt"), output, { mode: 0o600 });
        return "test-output:" + id;
    } catch { return null; }
}

function detectJsTestFiles(target: string): string[] | undefined {
    try {
        const stat = lstatSync(target);
        if (stat.isSymbolicLink()) return undefined;
        if (stat.isFile()) return JS_TEST_FILE.test(target) ? [target] : undefined;
        if (!stat.isDirectory()) return undefined;
        const jsFiles: string[] = [];
        let hasPythonTests = false;
        const queue: string[] = [target];
        let visited = 0;
        while (queue.length > 0 && visited < 200) {
            const dir = queue.shift()!;
            for (const entry of readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
                if (entry.isSymbolicLink()) continue;
                if (entry.isDirectory()) {
                    if (!SNAPSHOT_SKIP_DIRS.has(entry.name) && entry.name !== "build") {
                        queue.push(join(dir, entry.name));
                    }
                    continue;
                }
                if (!entry.isFile()) continue;
                visited += 1;
                if (/^(?:test_.*\.py|.*_test\.py)$/iu.test(entry.name)) {
                    hasPythonTests = true;
                } else if (JS_TEST_FILE.test(entry.name) && jsFiles.length < 64) {
                    jsFiles.push(join(dir, entry.name));
                }
            }
        }
        return !hasPythonTests && jsFiles.length > 0 ? jsFiles : undefined;
    } catch {
        return undefined;
    }
}

function parseNodeTapFacts(output: string, exitCode: number | null): Record<string, any> | undefined {
    const lines = output.replace(/\r\n/g, "\n").split("\n");
    let planIndex = -1;
    for (let i = lines.length - 1; i >= 0; i--) {
        if (/^1\.\.\d+$/u.test(lines[i].trim())) {
            planIndex = i;
            break;
        }
    }
    if (planIndex < 0) return undefined;
    const summary: Record<string, number> = {};
    for (let i = planIndex + 1; i < lines.length; i++) {
        const m = /^#\s+(tests|pass|fail|cancelled|skipped)\s+(\d+)$/u.exec(lines[i].trim());
        if (m) summary[m[1]] = Number(m[2]);
    }
    if (summary.tests === undefined || summary.pass === undefined || summary.fail === undefined) {
        return undefined;
    }
    const cancelled = summary.cancelled ?? 0;
    const skipped = summary.skipped ?? 0;
    let status = "infra_error";
    if (cancelled > 0) status = "cancelled";
    else if (summary.tests === 0 || (exitCode === 0 && summary.pass === 0 && summary.fail === 0)) status = "no_tests";
    else if (exitCode === 0 && summary.pass > 0 && summary.fail === 0) status = "passed";
    else if (summary.fail > 0) status = "failed";
    return {
        runner: "node-test",
        version: process.version,
        selected: summary.tests,
        passed: summary.pass,
        failed: summary.fail,
        skipped,
        status,
    };
}

function runNodeTests(cwd: string, files: readonly string[], expr: string, signal?: AbortSignal): Promise<Outcome> {
    if (signal?.aborted) return Promise.resolve({ exitCode: null, termination: "cancelled", output: "" });
    return new Promise((done) => {
        const args = ["--test", "--test-reporter=tap"];
        if (expr) args.push("--test-name-pattern", expr);
        args.push(...files);
        const child = spawn(process.execPath, args, {
            cwd, detached: process.platform !== "win32", env: { ...process.env },
            stdio: ["ignore", "pipe", "pipe"],
        });
        const chunks: Buffer[] = [];
        let bytes = 0, termination = "exited", settled = false;
        let escalation: ReturnType<typeof setTimeout> | undefined;
        const kill = (force: boolean) => {
            try {
                if (child.pid && process.platform !== "win32") process.kill(-child.pid, force ? "SIGKILL" : "SIGTERM");
                else child.kill(force ? "SIGKILL" : "SIGTERM");
            } catch { /* Process group already exited. */ }
        };
        const stop = (reason: string) => {
            if (termination !== "exited") return;
            termination = reason; kill(false);
            escalation = setTimeout(() => kill(true), 250);
        };
        const abort = () => stop("cancelled");
        const timeout = Math.max(100, Math.min(120_000, Number(process.env.PIDECK_RUN_TESTS_TIMEOUT_MS) || 120_000));
        const timer = setTimeout(() => stop("timed_out"), timeout);
        signal?.addEventListener("abort", abort, { once: true });
        if (signal?.aborted) abort();
        const collect = (chunk: Buffer) => {
            const room = MAX_CAPTURE - bytes;
            chunks.push(chunk.subarray(0, Math.max(0, room))); bytes += Math.min(chunk.length, Math.max(0, room));
            if (chunk.length > room) stop("output_limit");
        };
        child.stdout!.on("data", collect); child.stderr!.on("data", collect);
        const finish = (exitCode: number | null) => {
            if (settled) return;
            settled = true; clearTimeout(timer); signal?.removeEventListener("abort", abort);
            if (termination !== "exited") kill(true);
            if (escalation) clearTimeout(escalation);
            const output = Buffer.concat(chunks).toString("utf8");
            const facts = termination === "exited" ? parseNodeTapFacts(output, exitCode) : undefined;
            done({ exitCode, termination, output, facts });
        };
        child.on("error", (error) => {
            termination = "spawn_error"; collect(Buffer.from(error.message));
            if (!child.pid) finish(null);
        });
        child.on("close", (code, killedBy) => {
            if (killedBy && termination === "exited") termination = "signal";
            finish(code);
        });
    });
}

function format(receipt: TestReceipt, output: string): string {
    const labels: Record<string, string> = {
        passed: `Тесты прошли: ${receipt.passed} passed.`, failed: `Тесты упали: ${receipt.failed} failed.`,
        no_tests: "Нет выполненных тестов: проверка не подтверждена.",
        unsupported: "Эти тесты требуют поддерживаемого runner; offline fallback их не проверил.",
        timed_out: "Тесты не завершились в отведённое время и были остановлены.",
        cancelled: "Проверка отменена пользователем.", output_limit: "Проверка остановлена: превышен лимит вывода.",
        infra_error: "Test runner недоступен или завершился с ошибкой окружения. Проверка не подтверждена.",
    };
    const fallback = receipt.runner.name === "zero-fixture" ? " offline zero-fixture fallback." : "";
    const head = `${labels[receipt.status]}${fallback}\nReceipt: ${receipt.receiptId}`;
    const text = receipt.status === "passed" ? head : `${head}\n${output.trim()}`;
    if (Buffer.byteLength(text, "utf8") <= 4096) return text;
    // Preserve both header/receipt and trailing assertion/traceback summary.
    const prefix = utf8HeadBounded(text, 1200);
    const suffix = utf8TailBounded(text, 2700);
    return `${prefix}\n[... средняя часть вывода сокращена ...]\n${suffix}`;
}

export default function pideckRunTests(pi: ExtensionAPI) {
    pi.on("input", (event) => { if (event.source !== "extension") shared.operationId = randomUUID(); });
    pi.registerTool({
        name: "run_tests", label: "Run tests",
        description: "Run pytest (or unittest / node --test for *.test.js/mjs/cjs) with a structured receipt.",
        parameters: Type.Object({
            path: Type.Optional(Type.String({ description: "Test file or directory inside the workspace", maxLength: 500 })),
            expr: Type.Optional(Type.String({ description: "pytest -k or node --test-name-pattern filter", maxLength: 200 })),
        }),
        async execute(_toolCallId, params, signal, _onUpdate, context) {
            const cwd = realpathSync(resolve(String(context?.cwd ?? process.cwd())));
            let rawPath = String(params.path ?? "").trim();
            let rawExpr = String(params.expr ?? "").trim();
            if (rawPath.length > 500 || rawExpr.length > 200) throw new Error("Test selection is too long");
            // Rescue pytest nodeid passed inside path (e.g. tests/test_slug.py::test_basic).
            const nodeIdx = rawPath.indexOf("::");
            if (nodeIdx > 0 && !existsSync(resolve(cwd, rawPath))) {
                const candidateFile = rawPath.slice(0, nodeIdx).trim();
                const nodeSuffix = rawPath.slice(nodeIdx + 2).split("::").map((p) => p.trim()).filter(Boolean).at(-1) ?? "";
                const candidateResolved = resolve(cwd, candidateFile);
                if ((candidateResolved === cwd || candidateResolved.startsWith(cwd + sep)) && existsSync(candidateResolved)) {
                    rawPath = candidateFile;
                    if (!rawExpr && nodeSuffix) rawExpr = nodeSuffix;
                }
            }
            const target = resolve(cwd, rawPath || ".");
            if (target !== cwd && !target.startsWith(cwd + sep)) throw new Error("path must stay inside the workspace");
            let expr = rawExpr.replace(/^(?:(?:python3?|py)\s+-m\s+)?pytest\s+-k\s+|^-k\s+/iu, "").trim();
            if ((expr.startsWith('"') && expr.endsWith('"')) || (expr.startsWith("'") && expr.endsWith("'"))) expr = expr.slice(1, -1);
            const operationId = currentTestOperation(cwd), before = workspaceSnapshot(cwd), started = performance.now();
            const jsFiles = process.env.PIDECK_RUN_TESTS_PYTHON ? undefined : detectJsTestFiles(target);
            const outcome = jsFiles
                ? await runNodeTests(cwd, jsFiles, expr, signal)
                : await run(cwd, target, expr, signal);
            const facts = outcome.facts;
            const count = (key: string) => Number.isSafeInteger(facts?.[key]) && facts![key] >= 0 ? facts![key] as number : null;
            let status = outcome.termination === "exited" && states.has(facts?.status) ? facts!.status : "infra_error";
            if (["cancelled", "timed_out", "output_limit"].includes(outcome.termination)) status = outcome.termination;
            if (status === "passed" && (outcome.exitCode !== 0 || !count("selected") || !count("passed") || count("failed") !== 0)) status = "infra_error";
            const receipt: TestReceipt = {
                schemaVersion: 1, receiptId: randomUUID(), operationId, workspaceId: digest(cwd),
                snapshotId: before, currentSnapshotId: workspaceSnapshot(cwd),
                runner: { name: typeof facts?.runner === "string" ? facts.runner : (jsFiles ? "node-test" : "python"), version: typeof facts?.version === "string" ? facts.version : null },
                invocationFingerprint: digest(JSON.stringify([jsFiles ? process.execPath : (process.env.PIDECK_RUN_TESTS_PYTHON || "python3"), target, expr])),
                selection: { path: rawPath || ".", expression: expr },
                selected: count("selected"), passed: count("passed"), failed: count("failed"), skipped: count("skipped"),
                status, terminationReason: outcome.termination, exitCode: outcome.exitCode,
                durationMs: Math.round(performance.now() - started), artifactId: artifact(outcome.output),
            };
            return { content: [{ type: "text", text: format(receipt, outcome.output) }],
                details: { receipt, runner: receipt.runner.name, path: target, expr, status: outcome.exitCode,
                    timedOut: status === "timed_out", bytes: Buffer.byteLength(outcome.output) } };
        },
    });
}

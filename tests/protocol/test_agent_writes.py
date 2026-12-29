"""Run the actual pinned RPC client against deterministic streamed tool calls."""
import json
import os
import queue
import subprocess
import tempfile
import threading
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

RUNTIME = Path(__file__).resolve().parents[2] / "app/src/main/assets/runtime"
MODEL = "qwen4-tarkh"
SHA = "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993"


class Model(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(request)
        steps = self.server.steps
        step = steps(request) if callable(steps) else next(steps, "EXTRA STEP")
        if isinstance(step, str):
            delta, finish = {"content": step}, "stop"
        else:
            name, args = step
            function = {"name": name, "arguments": args if isinstance(args, str) else json.dumps(args)}
            delta = {"tool_calls": [{"type": "function", "index": 0, "function": function, "id": "call_" + uuid.uuid4().hex}]}
            finish = "tool_calls"
        used = 12000 * len(self.server.requests) if self.server.large else 7000

        def frame(content, stop=None):
            chunk = {"id":"fixture", "object":"chat.completion.chunk", "model":MODEL,
                     "choices":[{"index":0,"delta":content,"finish_reason":stop}]}
            if stop:
                chunk["usage"] = {"prompt_tokens": used, "completion_tokens": 50, "total_tokens": used + 50}
            return b"data: " + json.dumps(chunk).encode() + b"\n\n"
        body = frame({"role":"assistant", **delta}) + frame({}, finish) + b"data: [DONE]\n\n"
        if self.server.large:
            # An invalid frame above the physical limit must not poison later progress.
            def progress(n):
                obj = {"prompt_progress": {"processed": n, "total": n}}
                return b"data: " + json.dumps(obj).encode() + b"\n\n"
            # Tarkh 2.4.2 sends the assistant role before any progress frames.
            body = (frame({"role": "assistant"}) + progress(self.server.large + 1)
                    + progress(used) + frame(delta) + frame({}, finish) + b"data: [DONE]\n\n")
        self.send_response(200)
        self.send_header("Content-Type","text/event-stream")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class AgentWritesTest(unittest.TestCase):
    def replay(self, steps, approvals, prompt=None, *, window=16384, turns=None):
        binary = os.environ.get("PIDECK_PI_BIN")
        if not binary:
            self.skipTest("Set PIDECK_PI_BIN to Pi 1.12.0")
        server = ThreadingHTTPServer(("127.0.0.1", 0), Model)
        server.requests = []
        server.large = window if turns else None
        server.steps = steps if callable(steps) else iter(steps)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = Path(tmp.name)
        agent = base/"agent"
        agent.mkdir()
        workspace = base/"workspace"
        workspace.mkdir()
        (agent/"settings.json").write_text(json.dumps({"compaction":{"enabled":False}}))
        (agent/"models.json").write_text(json.dumps({"providers":{"pideck":{
            "baseUrl":f"http://127.0.0.1:{server.server_port}/v1", "api":"openai-completions","apiKey":"test",
            "models":[{"id":MODEL,"name":"Fixture","input":["text"],"reasoning":False,"maxTokens":768,
                       "contextWindow":window + 4096,"cost":{"input":0,"output":0,"cacheRead":0,"cacheWrite":0}}]}}}))
        env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1", PI_CODING_AGENT_DIR=str(agent), PIDECK_HOME=str(base), PI_OFFLINE="1",
                   PIDECK_AGENT_MODE="agent", PIDECK_ACCESS_PROFILE="confirm_changes", PIDECK_HASHLINE_APPROVAL="required",
                   PIDECK_MODEL_SHA256=SHA, PIDECK_REAL_CONTEXT_WINDOW=str(window), PIDECK_SYSTEM_PROMPT_MODE="default")
        args = [binary, "--mode","rpc","--provider","pideck","--model",MODEL,"--thinking","off","--approve",
                "--offline","--no-extensions","--no-mcp","--no-skills","--no-builtin-tools",
                "--tools","read,pideck_bash,pideck_write,pideck_edit_text"]
        if prompt:
            # Bind the fake transport in the web extension only. The CLI installs its own globals.
            web = base / "pideck-web-tools.ts"
            web.write_text(Path(__file__).with_name("web-fixture.cjs").read_text()
                           + (RUNTIME / web.name).read_text())
            args[-1] += ",web_research"
            args.extend(["--extension", str(web)])
        if turns:
            args.extend(["--extension", str(RUNTIME/"pideck-prefill.ts")])
        for ext in ("hashline-edit", "context-guard", "tool-router", "permission-gate"):
            args.extend(["--extension",str(RUNTIME/f"pideck-{ext}.ts")])
        events, received, errors = queue.Queue(), [], []
        process = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   cwd=workspace, env=env, text=True)
        def send(data):
            process.stdin.write(json.dumps(data)+"\n")
            process.stdin.flush()
        def read():
            for line in process.stdout:
                events.put(json.loads(line))
            events.put({"type":"eof"})
        threads=[threading.Thread(target=read),threading.Thread(target=lambda:errors.extend(process.stderr.readlines()))]
        for thread in threads:
            thread.start()
        try:
            messages = iter(turns or [prompt or "Create demo.py and run tests in this directory. Report numbers."])
            def submit(text):
                operation = {"schemaVersion": 1, "operationId": str(uuid.uuid4()), "workspace": str(workspace)}
                (base / "active-operation.json").write_text(json.dumps(operation))
                send({"type": "prompt", "message": text})
            submit(next(messages))
            for _ in range(1000):
                event = events.get(timeout=15)
                received.append(event)
                if event["type"] == "extension_ui_request" and event["method"] == "confirm":
                    self.assertTrue(approvals, event)
                    required = approvals.pop(0)
                    self.assertIn(required, event["message"])
                    send({"type":"extension_ui_response","id":event["id"],"confirmed":True})
                if event["type"] == "agent_settled":
                    upcoming = next(messages, None)
                    if upcoming is not None:
                        submit(upcoming)
                        continue
                    break
                if event["type"] == "eof":
                    break
            self.assertEqual(received[-1]["type"],"agent_settled",errors)
        finally:
            process.stdin.close()
            process.terminate()
            try:
                process.wait(timeout=4)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            for thread in threads:
                thread.join()
            process.stdout.close()
            process.stderr.close()
        if turns:
            progress = [json.loads(e["statusText"]) for e in received if e.get("statusKey") == "pideck-prefill"]
            self.assertEqual([e["processed"] for e in progress],
                             [12000 * i for i in range(1, len(turns) + 1)])
            self.assertEqual(len({e["operationId"] for e in progress}), len(turns))
        self.assertFalse(approvals, errors + [(r["toolName"],str(r["result"])[:160]) for r in received if r["type"]=="tool_execution_end"])
        results=[e for e in received if e["type"]=="tool_execution_end"]
        answers=[e["message"] for e in received if e["type"]=="message_end" and e["message"]["role"]=="assistant"]
        self.assertTrue(answers,errors)
        return workspace,server.requests,results,"".join(c["text"] for c in answers[-1]["content"] if c["type"]=="text")

    def test_invalid_write_retries_only_once_before_validation(self):
        bad = ("pideck_write", '{"path":"demo.py","content":"broken "private"')
        workspace,req,results,answer = self.replay([bad,bad],[])
        self.assertFalse((workspace/"demo.py").exists())
        self.assertEqual(len(results),2,results)
        self.assertTrue(all(r["isError"] for r in results))
        self.assertIn("Retry once",req[1]["messages"][-1]["content"])
        self.assertNotIn("private",req[1]["messages"][-1]["content"])
        self.assertEqual(len(req),2)
        self.assertIn("JSON",answer)

    def test_confirmed_readback_allows_edit_and_flags_unverified_decimal(self):
        workspace,req,results,answer = self.replay([
            ("pideck_write", {"path":"demo.py","content":"print(0)\n"}),
            ("pideck_edit_text", {"path":"demo.py","oldText":"print(0)","newText":"print(2.12345678)"}),
            ("pideck_bash", {"command":"python3 demo.py"}),
            "Result 2.12345678. Other 9.12345678."],["demo.py","demo.py","python3 demo.py"])
        self.assertEqual((workspace/"demo.py").read_text(),"print(2.12345678)\n")
        self.assertEqual([r["isError"] for r in results],[False]*3,results)
        self.assertIn("9.12345678 is not confirmed",answer)
        self.assertEqual(len(req),4)
        for a,b in zip(req,req[1:]):
            self.assertEqual(a["tools"],b["tools"])
            self.assertEqual(a["messages"],b["messages"][:len(a["messages"])])

    def test_research_recovers_with_direct_page_and_executes_code(self):
        prompt = "First search the web for a demo. Then create a Python module demo.py and run tests."
        search = ("web_research", {"request": "demo", "maxSources": 1})
        direct = ("web_research", {"request": "https://example.com/fixture"})
        write = ("pideck_write", {"path": "demo.py", "content": "assert 2 + 2 == 4\nprint('passed')\n"})
        run = ("pideck_bash", {"command": "python3 demo.py"})
        _, req, results, answer = self.replay(
            [search, direct, write, run, "Test passed."], ["demo.py", "python3 demo.py"], prompt)
        self.assertEqual([r["isError"] for r in results], [True, False, False, False], results)
        self.assertIn("HTTP 202", str(results[0]["result"]))
        self.assertIn("Never repeat", str(req[1]["messages"][-1]["content"]))
        self.assertIn("Example data", str(results[1]["result"]))
        self.assertIn("passed", str(results[-1]["result"]))
        self.assertEqual(answer, "Test passed.")

    def test_failed_research_does_not_write_files(self):
        prompt = "First search the web for a demo. Then implement a Python module demo.py."
        search = ("web_research", {"request": "demo", "maxSources": 1})
        workspace, req, results, answer = self.replay(
            [search, search, ("pideck_write", {"path": "demo.py", "content": "unverified"})],
            [], prompt)
        self.assertFalse((workspace / "demo.py").exists())
        self.assertEqual(len(req), 2)
        self.assertEqual([r["isError"] for r in results], [True, True], results)
        self.assertIn("HTTP 202", str(results[0]["result"]))
        self.assertIn("No files were changed", answer)

    def test_fallback_404_is_not_a_source(self):
        prompt = "First search the web for a demo. Then create a Python module demo.py."
        missing = ("web_research", {"request": "https://example.com/missing"})
        search = ("web_research", {"request": "demo", "maxSources": 1})
        workspace, _, results, answer = self.replay([search, missing], [], prompt)
        self.assertEqual([r["isError"] for r in results], [True, True], results)
        self.assertFalse((workspace / "demo.py").exists())
        self.assertIn("No files were changed", answer)

    def test_extended_window_retains_multiple_turns_and_reports_progress(self):
        # Test Pi transport and physical limits, not the model's tokenizer or recall.
        for window, count in [(32768, 2), (65536, 5)]:
            with self.subTest(window=window):
                turns = [f"entry-{i} " + " abc" * 12000 + f" end-{i}" for i in range(count)]
                self.assertTrue(all(len(t.encode()) <= 65536 for t in turns))
                _, requests, tools, answer = self.replay(["OK"] * count, [], window=window, turns=turns)
                self.assertEqual(answer, "OK")
                self.assertFalse(tools)
                self.assertEqual(len(requests), count)
                self.assertTrue(all(r.get("return_progress") for r in requests))
                history = json.dumps(requests[-1]["messages"])
                for entry in turns:
                    self.assertIn(entry, history)

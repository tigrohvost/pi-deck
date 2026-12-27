"""Measure host loopback latency of a ready event on a reused bridge connection."""

import json
import statistics
import sys
import threading
import time
from http.client import HTTPConnection
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/assets/runtime"))
from pideck_runtime import bridge  # noqa: E402


class NagleHandler(bridge.BridgeHandler):
    disable_nagle_algorithm = False


def measure(handler, polls=30):
    event = {"sequence": 1, "type": "MODEL_OUTPUT_DELTA", "payload": {"delta": "ok"}}
    # Replay one ready event to isolate HTTP overhead from generation and disk I/O.
    fixture = SimpleNamespace(
        bridge_instance_id="bench",
        token=b"A" * 43,
        journal=SimpleNamespace(sequence=1, after=lambda cursor, timeout: (False, [event])),
    )
    samples = []
    with bridge.BridgeHttpServer(("127.0.0.1", 0), fixture) as server:
        server.RequestHandlerClass = handler
        thread = threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True)
        thread.start()
        client = HTTPConnection(*server.server_address, timeout=2)
        try:
            for _ in range(polls + 1):
                start = time.perf_counter_ns()
                client.request(
                    "GET", "/v1/events?after=0&timeoutMs=0",
                    headers={"X-PiDeck-Token": fixture.token.decode("ascii")},
                )
                with client.getresponse() as response:
                    body = response.read()
                    samples.append((time.perf_counter_ns() - start) / 1e6)
                    if response.will_close or json.loads(body)["events"] != [event]:
                        raise RuntimeError("Expected a keep-alive response with one delta")
        finally:
            client.close()
            server.shutdown()
            thread.join()
    return statistics.median(samples[1:])  # Exclude the connection setup request.


if __name__ == "__main__":
    for handler in (NagleHandler, bridge.BridgeHandler):
        print(f"{handler.__name__} median event poll: {measure(handler):.3f} ms")
